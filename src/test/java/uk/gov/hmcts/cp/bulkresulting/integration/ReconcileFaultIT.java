package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;

import com.github.tomakehurst.wiremock.WireMockServer;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.TextMessage;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.cp.ReconcileHearingReader;
import uk.gov.hmcts.cp.bulkresulting.events.jms.HearingOutcomeListener;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.HearingReadKey;
import uk.gov.hmcts.cp.bulkresulting.reconcile.HearingRecordReader;
import uk.gov.hmcts.cp.bulkresulting.reconcile.NoOpReconcileObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReadOutcome;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileDecider;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileSettings;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.scheduling.JdbcRunLock;
import uk.gov.hmcts.cp.bulkresulting.scheduling.ReconcileScheduler;
import uk.gov.hmcts.cp.bulkresulting.support.EmbeddedBroker;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineInvariants;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 006 SC-003 and the Edge Cases: the fault-injection suite, with reconcile's runs fired through the service's own
 * scheduler and 005's listener applying hearing's events from an embedded broker. A runner killed between two
 * changes, lost, late and repeated events, a clerk sharing, a slot re-taken, the cap lowered (the suite's cap is 5,
 * below the default 10), reconcile not running, the submitter's permission withdrawn, and a clerk's draft saved
 * over bulk's while the row is UNCONFIRMED. Each case ends with the SC-003 checks: reconcile sends no command, at
 * most one SUCCESS per hearing, each row of the case in exactly one final status where the case ends it, batch
 * counts equal to the rows, the draft-ownership record never back at an older version, and no slot above the cap
 * ({@link PipelineInvariants}). Dispatch is off, so only reconcile and 005 change the rows; for that reason this
 * suite does not show that the pipeline never shares a hearing twice ({@code MixedOutcomeRestartIT} does), that a
 * change cut off part way is never half applied ({@code ReconcileLockIT} does), or the race between an orphaned
 * slot's free and its taking ({@code OrphanedSlotIT} does). The repeated successes each carry a new event id, so
 * they show that a later success changes nothing; the inbox's de-duplication of one event id is 005's to test.
 * "A search racing a settlement may list a just-shared hearing once, with no label" is a stated tolerance of the
 * search's snapshot (spec Edge Cases), not tested here. The court, listing, reference data and hearing
 * answers not stubbed here are the local stack's ({@code docker/wiremock}); every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "bulkresulting.events.enabled=true", "spring.artemis.mode=native", "bulkresulting.events.sweep-interval=1h",
    "bulkresulting.pipeline.dispatch=off", "bulkresulting.pipeline.poll-interval=1h",
    "bulkresulting.inflight.max-hearings=5"})
@DisplayName("Fault injection: SC-003 and the edge cases")
class ReconcileFaultIT {

    /** The suite's {@code bulkresulting.inflight.max-hearings}, lowered from the default 10. */
    private static final int CAP = 5;
    private static final Duration PATIENCE = Duration.ofSeconds(30);
    private static final UUID SUBMITTER = PipelineRows.USER;
    private static final String OTHER_USER = "77777777-7777-4777-8777-000000000f01";
    private static final UUID CLERK = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-000000000f01");
    private static final String COURT_CENTRE = "11111111-1111-4111-8111-111111111111";
    private static final String DAY = PipelineRows.DAY;
    /** The local stack's first and second hearings at court B99ZZ99 on the day. */
    private static final UUID LISTED = UUID.fromString("33333333-3333-4333-8333-000000000001");
    private static final UUID OTHER_LISTED = UUID.fromString("33333333-3333-4333-8333-000000000002");
    /** The one offence {@link PipelineRows#TARGETS} reads, under its first defendant. */
    private static final UUID OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    private static final String SEARCH_PATH = "/hearings?ouCode=B99ZZ99&hearingDate=" + DAY;
    private static final String QUERY = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String SHARE_TYPE = "application/vnd.hearing.get-share-result-v2+json";
    private static final String SUCCESS_EVENT = "public.events.hearing.hearing-resulted-success";
    /** Past the 30-minute budget. */
    private static final String OVERDUE = "first_unconfirmed_at = now() - interval '31 minutes', "
            + "last_unconfirmed_at = now() - interval '31 minutes', updated_at = now() - interval '31 minutes', ";
    /** Past the 60 s settle delay and inside the budget. */
    private static final String RECENT = "first_unconfirmed_at = now() - interval '5 minutes', "
            + "last_unconfirmed_at = now() - interval '5 minutes', updated_at = now() - interval '5 minutes', ";
    private static final String STATUS = "status";
    private static final String FAILURE_CODE = "failure_code";
    private static final String GIVE_UP_CHECK = "give_up_check";
    private static final String STILL_UNCONFIRMED = "UNCONFIRMED";
    private static final String NOT_SHARED = "NOT_SHARED";
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));

    private static EmbeddedBroker broker;

    @LocalServerPort
    private int port;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private ConnectionFactory connectionFactory;
    @Autowired
    private ReconcileScheduler scheduler;
    @Autowired
    private JdbcReconcileStore store;
    @Autowired
    private ReconcileDecider decider;

    private final HttpClient http = HttpClient.newHttpClient();
    /** The ownership records as each case began, compared at its end. */
    private Map<String, Integer> ownersBefore = Map.of();

    @BeforeAll
    static void startDependencies() throws Exception {
        WIREMOCK.start();
        broker = EmbeddedBroker.start();
        broker.provisionSubscription();
    }

    @AfterAll
    static void stopDependencies() throws Exception {
        WIREMOCK.stop();
        broker.stop();
    }

    @DynamicPropertySource
    // A lambda, not broker::url: the broker is started after registration, and a method reference would bind null.
    @SuppressWarnings("PMD.LambdaCanBeMethodReference")
    static void dependencies(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> baseUrl(WIREMOCK));
        registry.add("authz.http.identity-url-template", () -> baseUrl(WIREMOCK)
                + "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions");
        registry.add("spring.artemis.broker-url", () -> broker.url());
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetToDefaultMappings();
        WIREMOCK.resetRequests();
        PipelineRows.clear(jdbc);
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
        jdbc.sql("DELETE FROM bulk_job_lock").update();
        ownersBefore = Map.of();
    }

    // ---------------------------------------------------------------- seeding

    /** A batch of the submitter's at the local stack's court on the day, one-line template, in progress. */
    private void batch(final UUID bulkId) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode)
                        VALUES (:b, :u, 'hash', CAST(:c AS uuid), CAST(:d AS date), CAST(:d AS date),
                                CAST(:t AS jsonb), 'NOT_PRESENT', CAST(:clerk AS jsonb), 'IN_PROGRESS', 1, 'enforce')""")
                .param("b", bulkId).param("u", SUBMITTER).param("c", COURT_CENTRE).param("d", DAY)
                .param("t", PipelineRows.TEMPLATE).param("clerk", PipelineRows.CLERK).update();
    }

    /** A row of the batch, read at version 3 with {@link PipelineRows#TARGETS}, then the assignments given. */
    private void seed(final UUID bulkId, final UUID hearing, final String status, final String step,
                     final String extra) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, read_targets,
                                                            version_read, updated_at)
                        VALUES (:b, :h, :s, :step, 1, CAST(:t AS jsonb), 3, now() - interval '10 minutes')""")
                .param("b", bulkId).param("h", hearing).param("s", status).param("step", step)
                .param("t", PipelineRows.TARGETS).update();
        if (!extra.isEmpty()) {
            jdbc.sql("UPDATE bulk_resulting_hearing SET " + extra + " WHERE bulk_id = :b AND hearing_id = :h")
                    .param("b", bulkId).param("h", hearing).update();
        }
    }

    private static String shareId(final UUID bulkId, final UUID hearing) {
        return bulkId + ":" + hearing + ":" + DAY + ":1:share";
    }

    /** UNCONFIRMED at SHARE_SENT, both defendants confirmed, attempt 1's share recorded, with the times given. */
    private void unconfirmed(final UUID bulkId, final UUID hearing, final String times) {
        seed(bulkId, hearing, STILL_UNCONFIRMED, "SHARE_SENT", times + "next_attempt_at = NULL, confirmed_defendant_ids = '{"
                + PipelineRows.D1 + "," + PipelineRows.D2 + "}', command_correlation_id = '" + shareId(bulkId, hearing)
                + "', share_correlation_ids = ARRAY['" + shareId(bulkId, hearing) + "']");
    }

    /** UNCONFIRMED and resumable: within its budget, its save confirmed, so 005 recorded ownership at 4. */
    private void resumable(final UUID bulkId, final UUID hearing) {
        unconfirmed(bulkId, hearing, RECENT);
        owner(bulkId, hearing, 4);
        draftAt(hearing, 4);
        share(hearing, "");
    }

    private void owner(final UUID bulkId, final UUID hearing, final int version) {
        jdbc.sql("""
                        INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
                        VALUES (:h, CAST(:d AS date), :v, :b)""")
                .param("h", hearing).param("d", DAY).param("v", version).param("b", bulkId).update();
    }

    /** A NOT_SHARED give-up, unverified, given up and last checked the intervals given ago. */
    private void givenUp(final UUID bulkId, final UUID hearing, final String givenUpAgo, final String checkedAgo) {
        seed(bulkId, hearing, NOT_SHARED, "SHARE_SENT", ("failure_code = 'OUTCOME_NOT_CONFIRMED', "
                + "given_up_at = now() - interval '%s', give_up_check = 'UNVERIFIED', "
                + "give_up_checked_at = now() - interval '%s', next_attempt_at = NULL").formatted(givenUpAgo,
                checkedAgo));
    }

    /** A row already final (SUCCESS) holding the slot given, as a fault left it: an orphaned slot. */
    private void orphan(final UUID bulkId, final int slot) {
        final UUID holder = UUID.randomUUID();
        seed(bulkId, holder, "SUCCESS", "SHARE_SENT", "next_attempt_at = NULL");
        holdSlot(bulkId, holder, slot);
    }

    /** An IN_PROGRESS row holding the slot given on both sides, as 004's claim leaves it. */
    private void active(final UUID bulkId, final int slot) {
        final UUID hearing = UUID.randomUUID();
        seed(bulkId, hearing, IN_PROGRESS, "SHARE_SENT", "next_attempt_at = now() + interval '1 minute'");
        holdSlot(bulkId, hearing, slot);
        jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = CAST(:s AS smallint) WHERE hearing_id = :h")
                .param("s", slot).param("h", hearing).update();
    }

    private void holdSlot(final UUID bulkId, final UUID hearing, final int slot) {
        jdbc.sql("""
                        UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() - interval '1 hour'
                        WHERE token_id = :s""")
                .param("b", bulkId).param("h", hearing).param("s", slot).update();
    }

    // ---------------------------------------------------------------- hearing's answers

    private static String sharePath(final UUID hearing) {
        return QUERY + hearing + "/" + DAY + "/share-results";
    }

    /** Hearing's share result for the hearing, answered to the submitter only. */
    private static void share(final UUID hearing, final String lines) {
        shareAnswer(hearing, 200, "{\"resultLines\": [" + lines + "]}");
    }

    private static void shareAnswer(final UUID hearing, final int status, final String body) {
        WIREMOCK.stubFor(get(urlPathEqualTo(sharePath(hearing))).atPriority(1)
                .withHeader("Accept", equalTo(SHARE_TYPE))
                .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json")
                        .withBody(body)));
    }

    /** Hearing's draft for the day at the version given, with one line, to any user. */
    private static void draftAt(final UUID hearing, final int version) {
        WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + hearing + "/" + DAY + "/draft-result")).atPriority(1)
                .willReturn(okJson("{\"version\": %d, \"hearingId\": \"%s\", \"resultLines\": {\"%s\": {}}}"
                        .formatted(version, hearing, UUID.randomUUID()))));
    }

    /** This batch's line for the offence read, shared on the day. */
    private static String ours(final UUID bulkId, final UUID hearing) {
        return """
                {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "%s"}"""
                .formatted(ResultLineIds.lineId(bulkId, hearing, OFFENCE, 0), OFFENCE, DAY);
    }

    /** A clerk's line for the offence read, shared on the day in Manage Hearing. */
    private static String clerks() {
        return """
                {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "%s", "delegatedPowers": {"userId": "%s"}}"""
                .formatted(UUID.randomUUID(), OFFENCE, DAY, CLERK);
    }

    private void publish(final UUID eventId, final String correlation, final String payload) {
        final JmsTemplate jms = new JmsTemplate(connectionFactory);
        jms.setPubSubDomain(true);
        jms.send(HearingOutcomeListener.DESTINATION, session -> {
            final TextMessage message = session.createTextMessage("""
                    {"_metadata": {"id": "%s", "name": "%s", "correlation": {"client": "%s"}}%s}"""
                    .formatted(eventId, SUCCESS_EVENT, correlation, payload));
            message.setStringProperty("CPPNAME", SUCCESS_EVENT);
            return message;
        });
    }

    /** Bulk's share success for attempt 1, published and waited for until 005 has applied it; its event id. */
    private UUID success(final UUID bulkId, final UUID hearing) {
        final UUID eventId = UUID.randomUUID();
        publish(eventId, shareId(bulkId, hearing), ", \"hearingId\": \"%s\"".formatted(hearing));
        await().atMost(PATIENCE).until(() -> jdbc.sql(
                        "SELECT count(*) FROM bulk_event_inbox WHERE event_id = :e AND state = 'APPLIED'")
                .param("e", eventId).query(Integer.class).single() == 1);
        return eventId;
    }

    // ---------------------------------------------------------------- running and reading

    /** One run under a fresh lease, fired through the service's scheduler. */
    private void reconcile() {
        jdbc.sql("DELETE FROM bulk_job_lock").update();
        scheduler.fire();
    }

    private Map<String, Object> row(final UUID hearing) {
        return jdbc.sql("""
                        SELECT h.status, h.step, h.attempt, h.failure_code, h.give_up_check, h.shared_by,
                               h.row_version, h.inflight_slot, h.next_attempt_at <= now() AS due,
                               h.resumed_at IS NOT NULL AS resumed, h.given_up_at, h.give_up_checked_at,
                               s.token_id AS held_slot
                        FROM bulk_resulting_hearing h
                        LEFT JOIN bulk_inflight s ON s.hearing_id = h.hearing_id AND s.bulk_id = h.bulk_id
                        WHERE h.hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    private Map<String, Object> batchRow(final UUID bulkId) {
        return jdbc.sql("SELECT status, hearing_count, done_count, failed_count FROM bulk_resulting WHERE bulk_id = :b")
                .param("b", bulkId).query().singleRow();
    }

    private boolean slotFree(final int slot) {
        return jdbc.sql("SELECT hearing_id IS NULL AND bulk_id IS NULL AND taken_at IS NULL FROM bulk_inflight "
                + "WHERE token_id = :s").param("s", slot).query(Boolean.class).single();
    }

    private Map<String, Integer> owners() {
        final Map<String, Integer> owners = new HashMap<>();
        jdbc.sql("SELECT hearing_id, hearing_day, version_written FROM bulk_draft_owner").query()
                .listOfRows().forEach(owner -> owners.put(owner.get("hearing_id") + "|" + owner.get("hearing_day"),
                        (Integer) owner.get("version_written")));
        return owners;
    }

    /** Notes the ownership records as the case begins. */
    private void ownershipNoted() {
        ownersBefore = owners();
    }

    private List<String> listedFor(final String user) throws IOException, InterruptedException {
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                        URI.create(baseUrl(port) + "/bulkresulting" + SEARCH_PATH)).header("CJSCPPUID", user).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("search as %s", user).isEqualTo(200);
        return MAPPER.readTree(response.body()).get("groups").valueStream()
                .flatMap(group -> group.get("hearings").valueStream())
                .map(row -> row.get("hearingId").asString()).toList();
    }

    /** Asserts the listed hearing hidden from the submitter and another user, the other one listed. */
    private void assertHiddenFromSearch() throws IOException, InterruptedException {
        for (final String user : List.of(SUBMITTER.toString(), OTHER_USER)) {
            assertThat(listedFor(user)).as("hidden from %s", user).doesNotContain(LISTED.toString())
                    .contains(OTHER_LISTED.toString());
        }
    }

    /**
     * SC-003, as far as this suite can show it: reconcile sends no command (dispatch is off); at most one SUCCESS per
     * hearing on a day; for each batch given, every row final, the batch final and its counts equal to its rows; no
     * ownership record back at an older version, nor gone; and {@link PipelineInvariants} at rest under the suite's
     * cap.
     */
    private void assertSc003(final UUID... finishedBatches) {
        assertThat(WIREMOCK.findAll(postRequestedFor(anyUrl()))).as("reconcile sends no command (dispatch is off)")
                .isEmpty();
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM (SELECT hearing_id FROM bulk_resulting_hearing WHERE status = 'SUCCESS'
                                              GROUP BY hearing_id, (SELECT hearing_day FROM bulk_resulting b
                                                                    WHERE b.bulk_id = bulk_resulting_hearing.bulk_id)
                                              HAVING count(*) > 1) twice""").query(Integer.class).single())
                .as("no hearing shared twice on a day").isZero();
        for (final UUID bulkId : finishedBatches) {
            assertThat(jdbc.sql("""
                            SELECT count(*) FROM bulk_resulting_hearing
                            WHERE bulk_id = :b AND status IN ('PENDING', 'IN_PROGRESS', 'UNCONFIRMED')""")
                    .param("b", bulkId).query(Integer.class).single()).as("every row final").isZero();
            assertThat(jdbc.sql("""
                            SELECT b.status IN ('COMPLETED', 'PARTIAL', 'FAILED') AND b.hearing_count = s.total
                                   AND b.done_count = s.done AND b.failed_count = s.failed
                            FROM bulk_resulting b CROSS JOIN LATERAL (
                                SELECT count(*) AS total,
                                       count(*) FILTER (WHERE status IN ('SUCCESS', 'SHARED_ELSEWHERE')) AS done,
                                       count(*) FILTER (WHERE status NOT IN ('SUCCESS', 'SHARED_ELSEWHERE',
                                                                             'NOT_TAKEN')) AS failed
                                FROM bulk_resulting_hearing h WHERE h.bulk_id = b.bulk_id) s
                            WHERE b.bulk_id = :b""").param("b", bulkId).query(Boolean.class).single())
                    .as("batch final, its counts equal to its rows: %s", batchRow(bulkId)).isTrue();
        }
        final Map<String, Integer> after = owners();
        ownersBefore.forEach((key, version) -> assertThat(after.get(key))
                .as("the ownership record of %s never back at an older version", key).isNotNull()
                .isGreaterThanOrEqualTo(version));
        PipelineInvariants.checkAtRest(jdbc, CAP);
    }

    // ---------------------------------------------------------------- the faults

    /** A runner of this instance's that is killed (stops dead) at its second share read. */
    private static final class InstanceKilled extends RuntimeException {

        private static final long serialVersionUID = 1L;

        InstanceKilled() {
            super("The instance was killed", null, false, false);
        }
    }

    /** The real reader, killed at the read numbered as given. */
    private static final class KilledAt implements HearingRecordReader {

        private final HearingRecordReader delegate;
        private final AtomicInteger reads = new AtomicInteger();
        private final int fatalRead;

        private KilledAt(final HearingRecordReader delegate, final int fatalRead) {
            this.delegate = delegate;
            this.fatalRead = fatalRead;
        }

        @Override
        public ReadOutcome readShare(final HearingReadKey key) {
            if (reads.incrementAndGet() == fatalRead) {
                throw new InstanceKilled();
            }
            return delegate.readShare(key);
        }

        @Override
        public ReadOutcome readDraft(final HearingReadKey key) {
            return delegate.readDraft(key);
        }
    }

    @Test
    @DisplayName("Killed instance: a runner killed between two changes leaves its lease; the change it made stands, "
            + "the row not reached is given up by the next run once the lease has lapsed, and no row is given up twice")
    void a_runner_killed_between_changes_should_leave_the_rest_to_the_next_run() {
        final UUID bulkId = UUID.randomUUID();
        batch(bulkId);
        final UUID first = UUID.randomUUID();
        final UUID second = UUID.randomUUID();
        unconfirmed(bulkId, first, OVERDUE.replace("31 minutes", "33 minutes"));
        unconfirmed(bulkId, second, OVERDUE);
        share(first, "");
        share(second, "");
        ownershipNoted();
        // The service's budget, period and settle delay; one read at a time with short timeouts, so the kill falls
        // between the two rows; a two-minute lease, so no stall of a busy machine cuts the run off, lapsed below by
        // moving it into the past on the database clock.
        final ReconcileSettings killedSettings = new ReconcileSettings(Duration.ofMinutes(5), Duration.ofMinutes(30),
                Duration.ofMinutes(2), Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1),
                Duration.ofSeconds(1), 1, 10, 50, Duration.ofHours(24), Duration.ofSeconds(60));
        final JdbcRunLock killedLock = new JdbcRunLock(jdbc, killedSettings.lockAtMostFor(),
                killedSettings.lockAtLeastFor(), killedSettings.runMargin(), "killed-instance", System::nanoTime);
        final ReconcileRunner killed = new ReconcileRunner(store, new KilledAt(new ReconcileHearingReader(
                baseUrl(WIREMOCK), Duration.ofSeconds(1), Duration.ofSeconds(1), new NoOpCallObserver()), 2), decider,
                new NoOpReconcileObserver(), killedSettings, System::nanoTime);
        final RunLease lease = killedLock.acquire().orElseThrow();

        assertThatThrownBy(() -> killed.run(lease)).isInstanceOf(InstanceKilled.class);

        final Map<String, Object> firstGivenUp = row(first);
        assertThat(firstGivenUp).as("the change made before the kill, whole").containsEntry(STATUS, NOT_SHARED)
                .containsEntry(GIVE_UP_CHECK, "VERIFIED").containsEntry("row_version", 1);
        assertThat(row(second)).as("the row not reached, untouched").containsEntry(STATUS, STILL_UNCONFIRMED)
                .containsEntry("given_up_at", null).containsEntry("row_version", 0);

        scheduler.fire();
        assertThat(row(second)).as("no run while the killed runner's lease holds").containsEntry(STATUS, STILL_UNCONFIRMED);

        jdbc.sql("UPDATE bulk_job_lock SET lock_until = clock_timestamp() - interval '1 millisecond'").update();
        scheduler.fire();

        assertThat(row(second)).as("given up by the next run").containsEntry(STATUS, NOT_SHARED)
                .containsEntry(GIVE_UP_CHECK, "VERIFIED");
        assertThat(row(first)).as("never given up twice").isEqualTo(firstGivenUp);
        assertThat(batchRow(bulkId)).containsEntry(STATUS, "FAILED").containsEntry("failed_count", 2);
        assertSc003(bulkId);
    }

    @Test
    @DisplayName("Lost event: no outcome ever comes for bulk's share; reconcile settles SUCCESS from hearing's record, "
            + "and the share is never sent again")
    void a_lost_share_success_should_be_settled_from_hearings_record() {
        final UUID bulkId = UUID.randomUUID();
        batch(bulkId);
        final UUID hearing = UUID.randomUUID();
        unconfirmed(bulkId, hearing, RECENT);
        share(hearing, ours(bulkId, hearing));
        ownershipNoted();

        reconcile();

        assertThat(row(hearing)).containsEntry(STATUS, "SUCCESS").containsEntry("shared_by", SUBMITTER)
                .containsEntry("held_slot", null);
        assertThat(batchRow(bulkId)).containsEntry(STATUS, "COMPLETED");
        assertSc003(bulkId);
    }

    @Test
    @DisplayName("Late and repeated events: a give-up made while hearing could not be read, then bulk's share success "
            + "late, then two more successes (new event ids): SUCCESS once, never changed back by reconcile")
    void a_late_then_repeated_success_should_win_once_and_stay() {
        final UUID bulkId = UUID.randomUUID();
        batch(bulkId);
        final UUID hearing = UUID.randomUUID();
        unconfirmed(bulkId, hearing, OVERDUE);
        shareAnswer(hearing, 503, "{}");
        ownershipNoted();
        reconcile();
        assertThat(row(hearing)).containsEntry(STATUS, NOT_SHARED).containsEntry(GIVE_UP_CHECK, "UNVERIFIED");
        assertThat(batchRow(bulkId)).containsEntry(STATUS, "FAILED");

        success(bulkId, hearing);
        final Map<String, Object> won = row(hearing);
        assertThat(won).as("the late success wins").containsEntry(STATUS, "SUCCESS").containsEntry(FAILURE_CODE, null)
                .containsEntry("shared_by", SUBMITTER);
        success(bulkId, hearing);
        success(bulkId, hearing);
        assertThat(row(hearing)).as("later successes change nothing").isEqualTo(won);
        reconcile();
        assertThat(row(hearing)).as("reconcile never changes it back").isEqualTo(won);
        assertThat(batchRow(bulkId)).containsEntry(STATUS, "COMPLETED").containsEntry("done_count", 1)
                .containsEntry("failed_count", 0);
        assertSc003(bulkId);
    }

    @Test
    @DisplayName("Clerk sharing: the day shared in Manage Hearing while UNCONFIRMED: SHARED_ELSEWHERE, the clerk "
            + "as sharer, never also SUCCESS")
    void a_clerk_sharing_the_day_should_settle_shared_elsewhere() {
        final UUID bulkId = UUID.randomUUID();
        batch(bulkId);
        final UUID hearing = UUID.randomUUID();
        unconfirmed(bulkId, hearing, RECENT);
        share(hearing, clerks());
        ownershipNoted();

        reconcile();

        assertThat(row(hearing)).containsEntry(STATUS, "SHARED_ELSEWHERE").containsEntry("shared_by", CLERK)
                .containsEntry(FAILURE_CODE, null);
        assertThat(batchRow(bulkId)).containsEntry(STATUS, "COMPLETED");
        assertSc003(bulkId);
    }

    @Test
    @DisplayName("Slot re-taken: an orphaned slot freed and taken again by a resumed row is not freed by the next "
            + "run; both sides of every slot agree")
    void a_slot_taken_again_should_not_be_freed() {
        final UUID bulkId = UUID.randomUUID();
        batch(bulkId);
        final UUID holders = UUID.randomUUID();
        batch(holders);
        orphan(holders, 1);
        final UUID hearing = UUID.randomUUID();
        resumable(bulkId, hearing);
        ownershipNoted();

        reconcile();

        final Map<String, Object> resumed = row(hearing);
        assertThat(resumed).as("resumed, holding a slot on both sides").containsEntry(STATUS, IN_PROGRESS)
                .containsEntry("resumed", true).containsEntry("due", true);
        assertThat(resumed.get("held_slot")).as("slot 1, freed and taken again by the resume").isEqualTo(1)
                .isEqualTo(resumed.get("inflight_slot"));
        PipelineInvariants.check(jdbc, CAP);

        reconcile();

        assertThat(row(hearing)).as("its slot not freed by the next run").isEqualTo(resumed);
        assertSc003();
    }

    @Test
    @DisplayName("Cap lowered from 10 to 5 with slots 1 to 5 held: an orphaned slot above the cap is freed, and a "
            + "resumed row takes no slot above 5 but waits, due")
    void a_lowered_cap_should_be_kept_by_the_resume_and_the_orphan_free() {
        final UUID bulkId = UUID.randomUUID();
        batch(bulkId);
        final UUID others = UUID.randomUUID();
        batch(others);
        for (int slot = 1; slot <= CAP; slot++) {
            active(others, slot);
        }
        orphan(others, 8);
        final UUID hearing = UUID.randomUUID();
        resumable(bulkId, hearing);
        ownershipNoted();

        reconcile();

        assertThat(slotFree(8)).as("the orphaned slot above the cap freed").isTrue();
        assertThat(row(hearing)).as("resumed with no slot, due, waiting for one").containsEntry(STATUS, IN_PROGRESS)
                .containsEntry("resumed", true).containsEntry("due", true).containsEntry("inflight_slot", null)
                .containsEntry("held_slot", null);
        assertThat(PipelineInvariants.held(jdbc)).as("only the five slots under the cap held").isEqualTo(CAP);
        assertSc003();
    }

    @Test
    @DisplayName("Reconcile not running: an UNCONFIRMED hearing stays UNCONFIRMED and hidden from every user")
    void with_reconcile_not_running_a_row_should_stay_unconfirmed_and_hidden() throws Exception {
        final UUID bulkId = UUID.randomUUID();
        batch(bulkId);
        unconfirmed(bulkId, LISTED, OVERDUE);
        final Map<String, Object> before = row(LISTED);
        ownershipNoted();

        assertHiddenFromSearch();

        assertThat(row(LISTED)).as("unchanged with no run").isEqualTo(before);
        assertSc003();
    }

    @Test
    @DisplayName("The submitter's permission withdrawn: UNCONFIRMED rows NOT_ELIGIBLE (NOT_PERMITTED); a give-up "
            + "check fails and stays unverified until its period ends, then expires unread")
    void a_withdrawn_permission_should_make_rows_not_eligible_and_fail_checks_until_their_period_ends() {
        final UUID bulkId = UUID.randomUUID();
        batch(bulkId);
        final UUID recent = UUID.randomUUID();
        final UUID overdue = UUID.randomUUID();
        unconfirmed(bulkId, recent, RECENT);
        unconfirmed(bulkId, overdue, OVERDUE);
        final UUID checkBatch = UUID.randomUUID();
        batch(checkBatch);
        final UUID checked = UUID.randomUUID();
        final UUID ended = UUID.randomUUID();
        givenUp(checkBatch, checked, "2 hours", "1 hour");
        givenUp(checkBatch, ended, "25 hours", "1 hour");
        jdbc.sql("""
                        UPDATE bulk_resulting SET status = 'FAILED', hearing_count = 2, failed_count = 2
                        WHERE bulk_id = :b""").param("b", checkBatch).update();
        WIREMOCK.stubFor(get(urlPathMatching(QUERY + "[0-9a-f-]+/" + DAY + "/share-results")).atPriority(1)
                .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                .willReturn(aResponse().withStatus(403).withHeader("Content-Type", "application/json").withBody("{}")));
        ownershipNoted();

        reconcile();

        for (final UUID hearing : List.of(recent, overdue)) {
            assertThat(row(hearing)).as("refused: NOT_ELIGIBLE").containsEntry(STATUS, "NOT_ELIGIBLE")
                    .containsEntry(FAILURE_CODE, "NOT_PERMITTED");
        }
        assertThat(row(checked)).as("the check failed: still unverified").containsEntry(STATUS, NOT_SHARED)
                .containsEntry(GIVE_UP_CHECK, "UNVERIFIED");
        assertThat(jdbc.sql("""
                        SELECT give_up_checked_at > now() - interval '1 minute' FROM bulk_resulting_hearing
                        WHERE hearing_id = :h""").param("h", checked).query(Boolean.class).single())
                .as("checked on this run (it was last checked an hour ago)").isTrue();
        assertThat(row(ended)).as("past its period: expired").containsEntry(STATUS, NOT_SHARED)
                .containsEntry(GIVE_UP_CHECK, "EXPIRED");
        assertThat(WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(sharePath(ended))))).as("an expired give-up is never read").isEmpty();
        assertSc003(bulkId, checkBatch);
    }

    @Test
    @DisplayName("A clerk's draft over bulk's while UNCONFIRMED: never resumed; given up NOT_SHARED at its "
            + "deadline; hidden from search as a draft that is not bulk's")
    void a_clerks_draft_over_bulks_should_not_be_resumed_and_should_be_given_up_and_hidden() throws Exception {
        final UUID bulkId = UUID.randomUUID();
        batch(bulkId);
        unconfirmed(bulkId, LISTED, RECENT);
        owner(bulkId, LISTED, 4);
        draftAt(LISTED, 5);
        share(LISTED, "");
        ownershipNoted();

        reconcile();

        assertThat(row(LISTED)).as("not resumed").containsEntry(STATUS, STILL_UNCONFIRMED).containsEntry("resumed", false)
                .containsEntry("attempt", 1);
        jdbc.sql("""
                        UPDATE bulk_resulting_hearing
                           SET first_unconfirmed_at = first_unconfirmed_at - interval '26 minutes',
                               last_unconfirmed_at = last_unconfirmed_at - interval '26 minutes'
                         WHERE hearing_id = :h""").param("h", LISTED).update();

        reconcile();

        assertThat(row(LISTED)).as("given up at D").containsEntry(STATUS, NOT_SHARED)
                .containsEntry(FAILURE_CODE, "OUTCOME_NOT_CONFIRMED").containsEntry("resumed", false);
        assertHiddenFromSearch();
        assertThat(owners()).as("006 writes no ownership record").isEqualTo(ownersBefore);
        assertSc003(bulkId);
    }
}

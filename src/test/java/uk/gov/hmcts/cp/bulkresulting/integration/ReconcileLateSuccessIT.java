package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.WireMockServer;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.TextMessage;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.events.jms.HearingOutcomeListener;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.scheduling.ReconcileScheduler;
import uk.gov.hmcts.cp.bulkresulting.support.EmbeddedBroker;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 006 User Story 3, scenarios 8, 10 and 12 (FR-022): a late share success with this batch's correlation id,
 * taken by 005's listener from an embedded broker and applied by 005, always wins over reconcile, and
 * reconcile never changes it back; and User Story 4's resumes joined to 005's late answers (FR-017a, FR-018a,
 * FR-020): a row resumed, or its save resent, by a real run, then attempt 1's own late event. The service's own context, with 005's events on and dispatch off, so
 * only reconcile's runs (fired here) and 005's applier touch the rows; hearing's share result is stubbed for
 * the batch's submitter. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.events.enabled=true", "spring.artemis.mode=native",
    "bulkresulting.events.sweep-interval=1h", "bulkresulting.pipeline.dispatch=off",
    "bulkresulting.pipeline.poll-interval=1h"})
@DisplayName("Late events after a give-up or a resume (US3 sc 8, 10, 12; US4; FR-018a, FR-022)")
class ReconcileLateSuccessIT {

    private static final Duration PATIENCE = Duration.ofSeconds(30);
    private static final String SUCCESS = "public.events.hearing.hearing-resulted-success";
    private static final String SAVED = "public.hearing.draft-result-saved";
    private static final String MANAGE = "public.hearing.manage-results-failed";
    private static final String SHARE_TYPE = "application/vnd.hearing.get-share-result-v2+json";
    private static final UUID OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    private static final String OVERDUE_TIMES = "first_unconfirmed_at = now() - interval '31 minutes', "
            + "last_unconfirmed_at = now() - interval '31 minutes', updated_at = now() - interval '31 minutes', ";
    /** Past the 60 s settle delay and within the 30-minute budget, so a run may resume the row. */
    private static final String RESUMABLE_TIMES = "first_unconfirmed_at = now() - interval '5 minutes', "
            + "last_unconfirmed_at = now() - interval '5 minutes', next_attempt_at = NULL, version_read = 3, ";
    private static final String STATUS = "status";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());

    private static EmbeddedBroker broker;

    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private ConnectionFactory connectionFactory;
    @Autowired
    private ReconcileScheduler scheduler;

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
        registry.add("bulkresulting.cp.base-url", () -> Loopback.baseUrl(WIREMOCK));
        registry.add("spring.artemis.broker-url", () -> broker.url());
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
        PipelineRows.clear(jdbc);
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
        jdbc.sql("DELETE FROM bulk_job_lock").update();
        PipelineRows.batch(jdbc, "NOT_PRESENT");
    }

    // ---------------------------------------------------------------- seeding and stubs

    /** An UNCONFIRMED row past its deadline at SHARE_SENT, its attempt 1 share recorded, with the park given. */
    private void overdue(final UUID hearing, final String park) {
        PipelineRows.row(jdbc, hearing, "UNCONFIRMED", "SHARE_SENT", OVERDUE_TIMES + "next_attempt_at = NULL, "
                + "version_read = 3, command_correlation_id = '" + PipelineRows.shareId(hearing) + "', "
                + "share_correlation_ids = ARRAY['" + PipelineRows.shareId(hearing) + "'], failure_code = "
                + (park == null ? "NULL" : "'" + park + "'"));
    }

    private static String sharePath(final UUID hearing) {
        return "/hearing-query-api/query/api/rest/hearing/hearings/" + hearing + "/" + PipelineRows.DAY
                + "/share-results";
    }

    private static void shareResult(final UUID hearing, final String lines) {
        WIREMOCK.stubFor(get(urlPathEqualTo(sharePath(hearing))).withHeader("Accept", equalTo(SHARE_TYPE))
                .withHeader("CJSCPPUID", equalTo(PipelineRows.USER.toString()))
                .willReturn(okJson("{\"resultLines\": [" + lines + "]}")));
    }

    /** Hearing's draft for the day at the version given, with one line. */
    private static void draftAt(final UUID hearing, final int version) {
        WIREMOCK.stubFor(get(urlPathEqualTo("/hearing-query-api/query/api/rest/hearing/hearings/" + hearing + "/"
                + PipelineRows.DAY + "/draft-result")).withHeader("CJSCPPUID", equalTo(PipelineRows.USER.toString()))
                .willReturn(okJson("{\"version\": %d, \"resultLines\": {\"%s\": {}}}"
                        .formatted(version, UUID.randomUUID()))));
    }

    private static void failingShareResult(final UUID hearing) {
        WIREMOCK.stubFor(get(urlPathEqualTo(sharePath(hearing))).willReturn(aResponse().withStatus(503)));
    }

    /** This batch's line for the target offence, shared on the day. */
    private static String ourLine(final UUID hearing) {
        return """
                {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "%s"}"""
                .formatted(ResultLineIds.lineId(PipelineRows.BULK, hearing, OFFENCE, 0), OFFENCE, PipelineRows.DAY);
    }

    private void publish(final UUID eventId, final String name, final String correlation, final String payload) {
        final JmsTemplate jms = new JmsTemplate(connectionFactory);
        jms.setPubSubDomain(true);
        jms.send(HearingOutcomeListener.DESTINATION, session -> {
            final TextMessage message = session.createTextMessage("""
                    {"_metadata": {"id": "%s", "name": "%s", "correlation": {"client": "%s"}}%s}"""
                    .formatted(eventId, name, correlation, payload));
            message.setStringProperty("CPPNAME", name);
            return message;
        });
    }

    /** The share success of attempt 1, waited for until 005 has applied it. */
    private UUID lateSuccess(final UUID hearing) {
        final UUID eventId = UUID.randomUUID();
        publish(eventId, SUCCESS, PipelineRows.shareId(hearing), ", \"hearingId\": \"%s\"".formatted(hearing));
        applied(eventId);
        return eventId;
    }

    private void applied(final UUID eventId) {
        await().atMost(PATIENCE).until(() -> jdbc.sql(
                        "SELECT count(*) FROM bulk_event_inbox WHERE event_id = :e AND state = 'APPLIED'")
                .param("e", eventId).query(Integer.class).single() == 1);
    }

    /** One reconcile run under a fresh lease, sending no command. */
    private void reconcile() {
        jdbc.sql("DELETE FROM bulk_job_lock").update();
        scheduler.fire();
        assertThat(WIREMOCK.findAll(postRequestedFor(anyUrl()))).as("no POST to any stub").isEmpty();
    }

    private Map<String, Object> row(final UUID hearing) {
        return jdbc.sql("""
                        SELECT status, failure_code, failure_detail, give_up_check, row_version,
                               given_up_at IS NOT NULL AS given_up
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    /** What a resume or a save resend writes, and the slot table's own side of the slot. */
    private Map<String, Object> resumedRow(final UUID hearing) {
        return jdbc.sql("""
                        SELECT h.status, h.step, h.attempt, h.version_read, h.attempts, h.failure_code,
                               h.resumed_at IS NOT NULL AS resumed, h.next_attempt_at <= now() AS due,
                               array_to_string(h.share_correlation_ids, ',') AS share_ids, h.inflight_slot,
                               s.token_id AS held_slot
                        FROM bulk_resulting_hearing h
                        LEFT JOIN bulk_inflight s ON s.hearing_id = h.hearing_id AND s.bulk_id = h.bulk_id
                        WHERE h.hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    private List<Map<String, Object>> owners(final UUID hearing) {
        return jdbc.sql("""
                        SELECT version_written, bulk_id FROM bulk_draft_owner
                        WHERE hearing_id = :h AND hearing_day = CAST(:d AS date)""")
                .param("h", hearing).param("d", PipelineRows.DAY).query().listOfRows();
    }

    private String reasonApplied(final UUID eventId) {
        return jdbc.sql("SELECT reason FROM bulk_event_inbox WHERE event_id = :e").param("e", eventId)
                .query(String.class).single();
    }

    private Map<String, Object> batch() {
        return jdbc.sql("SELECT status, done_count, failed_count FROM bulk_resulting WHERE bulk_id = :b")
                .param("b", PipelineRows.BULK).query().singleRow();
    }

    /** Whether the row records the submitter as its sharer and the kept event's receipt as its shared time. */
    private boolean sharedBySubmitterAtReceipt(final UUID eventId, final UUID hearing) {
        return jdbc.sql("""
                        SELECT h.shared_by = b.created_by AND h.shared_at = k.received_at
                        FROM bulk_resulting_hearing h JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                             JOIN bulk_event_inbox k ON k.event_id = :e
                        WHERE h.hearing_id = :h""").param("e", eventId).param("h", hearing)
                .query(Boolean.class).single();
    }

    /** Asserts the late success won: SUCCESS, the submitter at the receipt, the batch rolled up again. */
    private void assertSucceeded(final UUID eventId, final UUID hearing) {
        final Map<String, Object> row = row(hearing);
        assertThat(row.get(STATUS)).as("the late success wins").isEqualTo("SUCCESS");
        assertThat(row.get("failure_code")).isNull();
        assertThat(sharedBySubmitterAtReceipt(eventId, hearing)).as("the submitter, at the success's receipt").isTrue();
        assertThat(batch()).as("rolled up again").containsEntry(STATUS, "COMPLETED").containsEntry("done_count", 1)
                .containsEntry("failed_count", 0);
    }

    /** Asserts a further reconcile run changes nothing and reads nothing for the row. */
    private void assertReconcileLeavesIt(final UUID hearing) {
        final Map<String, Object> before = row(hearing);
        final Map<String, Object> rolledUp = batch();
        WIREMOCK.resetRequests();

        reconcile();

        assertThat(row(hearing)).as("reconcile never changes it back").isEqualTo(before);
        assertThat(batch()).isEqualTo(rolledUp);
        assertThat(WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(sharePath(hearing))))).as("not read again")
                .isEmpty();
    }

    // ---------------------------------------------------------------- scenarios

    @Test
    @DisplayName("US3 sc 8: a NOT_SHARED give-up (verified), then a late success: SUCCESS; reconcile leaves it")
    void a_late_success_after_a_verified_give_up_should_win() {
        final UUID hearing = UUID.randomUUID();
        overdue(hearing, null);
        shareResult(hearing, "");
        reconcile();
        assertThat(row(hearing)).containsEntry(STATUS, "NOT_SHARED").containsEntry("give_up_check", "VERIFIED");
        assertThat(batch()).containsEntry(STATUS, "FAILED");

        final UUID eventId = lateSuccess(hearing);

        assertSucceeded(eventId, hearing);
        assertReconcileLeavesIt(hearing);
    }

    @Test
    @DisplayName("US3 sc 8: an unverified NOT_SHARED give-up, then a late success: SUCCESS; no check reads or "
            + "changes it")
    void a_late_success_after_an_unverified_give_up_should_win_over_its_check() {
        final UUID hearing = UUID.randomUUID();
        overdue(hearing, null);
        failingShareResult(hearing);
        reconcile();
        assertThat(row(hearing)).containsEntry(STATUS, "NOT_SHARED").containsEntry("give_up_check", "UNVERIFIED");

        final UUID eventId = lateSuccess(hearing);

        assertSucceeded(eventId, hearing);
        assertReconcileLeavesIt(hearing);
    }

    @Test
    @DisplayName("US3 sc 8: a resumed row, then a late success of its earlier attempt's share: SUCCESS; "
            + "reconcile leaves it")
    void a_late_success_after_a_resume_should_win() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "READ", "attempt = 2, version_read = 3, "
                + "first_unconfirmed_at = now() - interval '20 minutes', "
                + "last_unconfirmed_at = now() - interval '10 minutes', resumed_at = now(), "
                + "command_correlation_id = '" + PipelineRows.shareId(hearing) + "', "
                + "share_correlation_ids = ARRAY['" + PipelineRows.shareId(hearing) + "']");

        final UUID eventId = lateSuccess(hearing);

        assertSucceeded(eventId, hearing);
        assertReconcileLeavesIt(hearing);
    }

    @Test
    @DisplayName("US3 sc 8, US4 sc 3: a row stopped at its share, resumed by a run, then attempt 1's late share success: "
            + "SUCCESS, its slot freed; reconcile leaves it")
    void a_late_success_after_a_resume_made_by_a_run_should_win() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "UNCONFIRMED", "SHARE_SENT", RESUMABLE_TIMES + "confirmed_defendant_ids = '{"
                + PipelineRows.D1 + "," + PipelineRows.D2 + "}', command_correlation_id = '"
                + PipelineRows.shareId(hearing) + "', share_correlation_ids = ARRAY['" + PipelineRows.shareId(hearing)
                + "']");
        jdbc.sql("""
                        INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
                        VALUES (:h, CAST(:d AS date), 4, :b)""")
                .param("h", hearing).param("d", PipelineRows.DAY).param("b", PipelineRows.BULK).update();
        shareResult(hearing, "");
        draftAt(hearing, 4);
        reconcile();
        final Map<String, Object> resumed = resumedRow(hearing);
        assertThat(resumed).as("resumed by the run, attempt 1's share kept").containsEntry(STATUS, "IN_PROGRESS")
                .containsEntry("step", "ATTENDANCE_SENT").containsEntry("attempt", 2).containsEntry("resumed", true)
                .containsEntry("share_ids", PipelineRows.shareId(hearing));
        assertThat(resumed.get("held_slot")).as("holding a slot").isNotNull().isEqualTo(resumed.get("inflight_slot"));

        final UUID eventId = lateSuccess(hearing);

        assertThat(reasonApplied(eventId)).isEqualTo("CHANGED");
        assertSucceeded(eventId, hearing);
        assertThat(resumedRow(hearing)).as("final: its slot freed on both sides, no longer due")
                .containsEntry("attempt", 2).containsEntry("inflight_slot", null).containsEntry("held_slot", null)
                .containsEntry("due", null);
        assertReconcileLeavesIt(hearing);
    }

    @Test
    @DisplayName("US4 sc 4, FR-018a: a save sent again by a run, then attempt 1's late draft-saved: the save confirmed "
            + "in attempt 2, ownership recorded at the version read plus one")
    void a_late_draft_saved_after_a_save_resend_made_by_a_run_should_confirm_the_save_and_record_ownership() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "UNCONFIRMED", "DRAFT_SENT", RESUMABLE_TIMES + "command_correlation_id = '"
                + PipelineRows.saveId(hearing) + "'");
        shareResult(hearing, "");
        draftAt(hearing, 3);
        reconcile();
        final Map<String, Object> resent = resumedRow(hearing);
        assertThat(resent).as("stepped back to its save by the run").containsEntry(STATUS, "IN_PROGRESS")
                .containsEntry("step", "READ").containsEntry("attempt", 2).containsEntry("resumed", true)
                .containsEntry("version_read", 3);
        assertThat(resent.get("held_slot")).as("holding a slot").isNotNull().isEqualTo(resent.get("inflight_slot"));
        assertThat(owners(hearing)).as("the resend records no ownership").isEmpty();
        final UUID eventId = UUID.randomUUID();

        publish(eventId, SAVED, PipelineRows.saveId(hearing), ", \"hearingId\": \"%s\"".formatted(hearing));
        applied(eventId);

        assertThat(reasonApplied(eventId)).isEqualTo("CHANGED");
        assertThat(resumedRow(hearing)).as("the save confirmed, due for its first attendance, the slot kept")
                .containsEntry(STATUS, "IN_PROGRESS").containsEntry("step", "DRAFT_SAVED").containsEntry("attempt", 2)
                .containsEntry("version_read", 3).containsEntry("attempts", 0).containsEntry("failure_code", null)
                .containsEntry("resumed", true).containsEntry("due", true)
                .containsEntry("inflight_slot", resent.get("inflight_slot"))
                .containsEntry("held_slot", resent.get("held_slot"));
        assertThat(owners(hearing)).as("005's record: this batch, at the version read plus one")
                .containsExactly(Map.of("version_written", 4, "bulk_id", PipelineRows.BULK));
        assertThat(batch()).containsEntry(STATUS, "IN_PROGRESS");
    }

    @Test
    @DisplayName("US3 sc 10: an ALL_TARGETS_SHARED_PENDING row given up as SHARED_ELSEWHERE (UNATTRIBUTED), then "
            + "a late success: SUCCESS, the submitter at the receipt; reconcile leaves it")
    void a_late_success_after_an_unattributed_give_up_should_win() {
        final UUID hearing = UUID.randomUUID();
        overdue(hearing, "ALL_TARGETS_SHARED_PENDING");
        shareResult(hearing, "");
        reconcile();
        assertThat(row(hearing)).containsEntry(STATUS, "SHARED_ELSEWHERE").containsEntry("failure_code",
                "UNATTRIBUTED");
        assertThat(batch()).containsEntry(STATUS, "COMPLETED");

        final UUID eventId = lateSuccess(hearing);

        assertSucceeded(eventId, hearing);
        assertReconcileLeavesIt(hearing);
    }

    @Test
    @DisplayName("US3 sc 12: a STATE 207 for bulk's share after the give-up leaves the row unchanged; the "
            + "unverified give-up is still corrected by its later check")
    void a_state_207_after_a_give_up_should_change_nothing_and_the_check_still_corrects() {
        final UUID hearing = UUID.randomUUID();
        overdue(hearing, null);
        failingShareResult(hearing);
        reconcile();
        final Map<String, Object> givenUp = row(hearing);
        assertThat(givenUp).containsEntry(STATUS, "NOT_SHARED").containsEntry("give_up_check", "UNVERIFIED");
        final Map<String, Object> failed = batch();
        final UUID rejection = UUID.randomUUID();

        publish(rejection, MANAGE, PipelineRows.shareId(hearing), (", \"hearingId\": \"%s\", \"error\": "
                + "{\"type\": \"STATE\", \"code\": \"207\", \"reason\": \"Synthetic free text\"}, "
                + "\"info\": {\"hearingDay\": \"%s\", \"lastUpdatedVersion\": 3}")
                .formatted(hearing, PipelineRows.DAY));
        applied(rejection);

        assertThat(row(hearing)).as("unchanged by the 207").isEqualTo(givenUp);
        assertThat(batch()).isEqualTo(failed);

        WIREMOCK.resetAll();
        shareResult(hearing, ourLine(hearing));
        reconcile();

        assertThat(row(hearing)).containsEntry(STATUS, "SUCCESS").containsEntry("give_up_check", "CORRECTED");
        assertThat(batch()).containsEntry(STATUS, "COMPLETED").containsEntry("done_count", 1);
    }
}

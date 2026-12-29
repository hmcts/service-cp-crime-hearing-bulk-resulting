package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.batch.RunFence;
import uk.gov.hmcts.cp.bulkresulting.config.ReconcileConfiguration;
import uk.gov.hmcts.cp.bulkresulting.cp.ReconcileHearingReader;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;
import uk.gov.hmcts.cp.bulkresulting.reconcile.CorrectionEvent;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ExpiryEvent;
import uk.gov.hmcts.cp.bulkresulting.reconcile.GiveUpCheck;
import uk.gov.hmcts.cp.bulkresulting.reconcile.GiveUpCheckRow;
import uk.gov.hmcts.cp.bulkresulting.reconcile.GiveUpEvent;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileDecider;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileFailureCode;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileSettings;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileStatus;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RowDecision;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunCounts;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunCutOffException;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunFailedException;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunOutcome;
import uk.gov.hmcts.cp.bulkresulting.reconcile.UnconfirmedRow;
import uk.gov.hmcts.cp.bulkresulting.scheduling.JdbcRunLock;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * 006 User Story 3 (scenarios 1, 3 to 7 and 9 to 11; FR-018a, FR-019 to FR-021a; data-model.md, Give-up
 * and Give-up check states; quickstart.md, the rows with {@code age=31}). Each run is the real runner,
 * called directly with a lease from {@link JdbcRunLock}, over the real store, fence, decider and reader;
 * hearing's share result is stubbed in WireMock for the submitter stored on the batch. Rows read two target
 * offences and the batch template has one line. The run's monotonic clock is the system's plus a skew the
 * reader may advance after each read, so a run reads exactly as many rows as a case needs; the database
 * clock is never moved, and a case that needs time to pass moves the rows' times back by SQL. No Spring
 * context: one schema migrated by Flyway from V1. Every fixture is synthetic.
 */
@Testcontainers
@DisplayName("Giving up after the budget and checking the give-ups (US3; FR-019 to FR-021a)")
class ReconcileGiveUpIT {

    private static final String SCHEMA = "reconcile_give_up";
    private static final Duration EVENT_WAIT = Duration.ofSeconds(60);
    private static final Duration BUDGET = Duration.ofMinutes(30);
    /** 004's idle limit for the move's transaction; the give-up writes run through the fence. */
    private static final Duration IDLE_LIMIT = Duration.ofSeconds(30);
    private static final ReconcileSettings SETTINGS = new ReconcileSettings(Duration.ofMinutes(5), BUDGET,
            Duration.ofSeconds(255), Duration.ofSeconds(30), Duration.ofSeconds(30), Duration.ofSeconds(2),
            Duration.ofSeconds(10), 1, 10, 50, Duration.ofHours(24), EVENT_WAIT);
    /**
     * The saturated run's settings, at the starting values' proportions but short: R = 660 s / (120 s + 100 s)
     * = 3 runs in a period, 1 to 4 checks a run, so the supported backlog is 12; the cutoff 90 s after the
     * lease, and a read admitted while 2 s are left.
     */
    private static final ReconcileSettings SATURATED = new ReconcileSettings(Duration.ofSeconds(120), BUDGET,
            Duration.ofSeconds(100), Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(1),
            Duration.ofSeconds(1), 1, 1, 4, Duration.ofSeconds(660), EVENT_WAIT);
    /** Interval plus lease of the saturated settings: how far the rows' times move back between its runs. */
    private static final int SATURATED_STEP_SECONDS = 220;
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777d01");
    private static final UUID CLERK = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-000000000d01");
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111d01");
    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000d01");
    private static final UUID BULK_2 = UUID.fromString("b0000000-0000-4000-8000-000000000d02");
    private static final UUID BATCH_REF = UUID.fromString("c0000000-0000-4000-8000-000000000d02");
    private static final UUID CASE = UUID.fromString("ca000000-0000-4000-8000-000000000d01");
    private static final UUID DEFENDANT = UUID.fromString("d0000000-0000-4000-8000-000000000d01");
    private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000d01");
    private static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000d02");
    private static final String DAY = "2026-12-01";
    private static final Instant DAY_START = Instant.parse("2026-12-01T00:00:00Z");
    private static final String TARGETS = """
            [{"caseId": "%s", "defendants": [{"defendantId": "%s", "offenceIds": ["%s", "%s"]}]}]"""
            .formatted(CASE, DEFENDANT, O1, O2);
    private static final String SHARE_TYPE = "application/vnd.hearing.get-share-result-v2+json";
    /** Not one of the service's correlation ids, so it gives the events no command reference. */
    private static final String COMMAND = "synthetic-command-reference";
    private static final UUID DEFENDANT_2 = UUID.fromString("d0000000-0000-4000-8000-000000000d02");
    /** Two defendants, the first read in both cases: the second is still at position 2. */
    private static final String TWO_DEFENDANTS = """
            [{"caseId": "%s", "defendants": [{"defendantId": "%s", "offenceIds": ["%s"]}]},
             {"caseId": "ca000000-0000-4000-8000-000000000d02", "defendants": [
                 {"defendantId": "%s", "offenceIds": []}, {"defendantId": "%s", "offenceIds": ["%s"]}]}]"""
            .formatted(CASE, DEFENDANT, O1, DEFENDANT, DEFENDANT_2, O2);
    private static final String CONFLICT_PENDING = "CONFLICT_PENDING";
    private static final String ALL_TARGETS_SHARED_PENDING = "ALL_TARGETS_SHARED_PENDING";
    private static final String NOT_SHARED = "NOT_SHARED";
    private static final String OUTCOME_NOT_CONFIRMED = "OUTCOME_NOT_CONFIRMED";
    private static final String STILL_UNCONFIRMED = "UNCONFIRMED";
    private static final String UNVERIFIED = "UNVERIFIED";
    private static final String VERIFIED = "VERIFIED";
    private static final String OVERDUE_AGE = "interval '31 minutes'";
    private static final String STATUS = "status";
    private static final String FAILURE_CODE = "failure_code";
    private static final String FAILURE_DETAIL = "failure_detail";
    private static final String GIVE_UP_CHECK = "give_up_check";
    private static final String GIVEN_UP_AT = "given_up_at";
    private static final String CHECKED_AT = "give_up_checked_at";
    private static final String ROW_VERSION = "row_version";
    private static final String UPDATED = "updated_recently";
    private static final String STEP = "step";
    /** 007 telemetry.md's name for the step of a row at SHARE_SENT. */
    private static final String SHARE_TOKEN = "share";
    private static final String GIVE_UP_VERIFIED = "giveUpVerified";
    private static final String PARKING_REASON = "parkingReason";
    private static final String GIVEN_UP_LINE = "hearing given up";
    private static final String EXPIRED_LINE = "give-up unverified at period end";
    private static final String CORRECTED_LINE = "give-up corrected";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());
    /** The run's monotonic clock: the system's plus this skew. */
    private static final AtomicLong SKEW = new AtomicLong();
    /** How far each read moves the run's monotonic clock on. */
    private static final AtomicLong ADVANCE_PER_READ = new AtomicLong();
    private static final LongSupplier CLOCK = () -> System.nanoTime() + SKEW.get();
    private static final AtomicReference<RunCounts> FINISHED = new AtomicReference<>();
    private static final List<GiveUpEvent> GIVEN_UP = new CopyOnWriteArrayList<>();
    private static final List<CorrectionEvent> CORRECTED = new CopyOnWriteArrayList<>();
    private static final List<ExpiryEvent> EXPIRED = new CopyOnWriteArrayList<>();

    private static JdbcClient client;
    private static DataSourceTransactionManager transactionManager;
    private static RunFence fence;

    /** The reader with its test-only pause point: moves the run's monotonic clock on after each read. */
    private static final class AdvancingReader extends ReconcileHearingReader {

        private AdvancingReader(final String baseUrl) {
            super(baseUrl, SETTINGS.connectTimeout(), SETTINGS.readTimeout(), new NoOpCallObserver());
        }

        @Override
        protected void pauseAt(final PausePoint point) {
            SKEW.addAndGet(ADVANCE_PER_READ.get());
        }
    }

    /** Records every hook call. */
    private static final class Recording implements ReconcileObserver {

        @Override
        public void hearingGivenUp(final GiveUpEvent event) {
            GIVEN_UP.add(event);
        }

        @Override
        public void giveUpCorrected(final CorrectionEvent event) {
            CORRECTED.add(event);
        }

        @Override
        public void giveUpExpired(final ExpiryEvent event) {
            EXPIRED.add(event);
        }

        @Override
        public void runFinished(final UUID runId, final RunOutcome outcome, final Instant start, final Instant end,
                                final RunCounts counts) {
            FINISHED.set(counts);
        }
    }

    /** A lease and a runner over the suite's schema with the given settings. */
    private record Rig(JdbcRunLock lock, ReconcileRunner runner, JdbcReconcileStore store) {
    }

    @BeforeAll
    static void start() {
        WIREMOCK.start();
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(SCHEMA).locations("classpath:db/migration").load().migrate();
        final String url = POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + SCHEMA;
        final DataSource dataSource = new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
        client = JdbcClient.create(dataSource);
        transactionManager = new DataSourceTransactionManager(dataSource);
        fence = new RunFence(client, ReconcileConfiguration.fenceTransactions(transactionManager), CLOCK);
    }

    @AfterAll
    static void stop() {
        WIREMOCK.stop();
    }

    @BeforeEach
    void empty() {
        WIREMOCK.resetAll();
        SKEW.set(0);
        ADVANCE_PER_READ.set(0);
        FINISHED.set(null);
        GIVEN_UP.clear();
        CORRECTED.clear();
        EXPIRED.clear();
        client.sql("DELETE FROM bulk_job_lock").update();
        client.sql("UPDATE bulk_resulting_hearing SET inflight_slot = NULL").update();
        client.sql("UPDATE bulk_inflight SET hearing_id = NULL, bulk_id = NULL, taken_at = NULL").update();
        for (final String table : List.of("bulk_draft_owner", "bulk_resulting_hearing", "bulk_resulting")) {
            client.sql("DELETE FROM " + table).update();
        }
    }

    // ---------------------------------------------------------------- rigs

    private static Rig rig(final ReconcileSettings settings) {
        final JdbcReconcileStore store = new JdbcReconcileStore(client, new TransactionTemplate(transactionManager),
                settings.giveUpBudget(), settings.eventWait(), settings.verificationPeriod(), IDLE_LIMIT,
                Duration.ofSeconds(5), fence,
                new NoOpPipelineObserver(), 10);
        final JdbcRunLock lock = new JdbcRunLock(client, settings.lockAtMostFor(), settings.lockAtLeastFor(),
                settings.runMargin(), "give-up-it", CLOCK);
        return new Rig(lock, new ReconcileRunner(store, new AdvancingReader(Loopback.baseUrl(WIREMOCK)),
                new ReconcileDecider(), new Recording(), settings, CLOCK), store);
    }

    private static Rig rig() {
        return rig(SETTINGS);
    }

    // ---------------------------------------------------------------- seeding

    private static void batch(final UUID bulkId, final UUID batchRef) {
        client.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode, batch_ref)
                        VALUES (:b, :u, 'hash', :c, CAST(:d AS date), CAST(:d AS date), CAST('[{}]' AS jsonb),
                                'NOT_PRESENT', CAST('{"firstName": "Synthetic"}' AS jsonb), 'IN_PROGRESS', 1,
                                'enforce', CAST(:ref AS uuid))""")
                .param("b", bulkId).param("u", SUBMITTER).param("c", COURT).param("d", DAY).param("ref", batchRef)
                .update();
    }

    private static void batch(final UUID bulkId) {
        batch(bulkId, null);
    }

    /**
     * An UNCONFIRMED row at the step, reading two offences, its park (or none), first and last UNCONFIRMED the
     * given intervals ago, last updated ten minutes ago, at row version 3, its last command's reference set.
     */
    private static UUID unconfirmed(final UUID bulkId, final String park, final String step, final String first,
                                    final String last) {
        final UUID hearing = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, failure_code, failure_detail,
                                                            command_correlation_id, first_unconfirmed_at,
                                                            last_unconfirmed_at, updated_at, row_version)
                        VALUES (:b, :h, 'UNCONFIRMED', :step, 1, 3, CAST(:targets AS jsonb), CAST(:park AS text),
                                CAST(:detail AS text), :command, now() - %s, now() - %s,
                                now() - interval '10 minutes', 3)""".formatted(first, last))
                .param("b", bulkId).param("h", hearing).param("step", step).param("targets", TARGETS)
                .param("park", park).param("detail", park == null ? null : "synthetic park detail")
                .param("command", COMMAND).update();
        return hearing;
    }

    private static UUID overdue(final UUID bulkId, final String park) {
        return unconfirmed(bulkId, park, "SHARE_SENT", OVERDUE_AGE, OVERDUE_AGE);
    }

    /** An unverified NOT_SHARED give-up at SHARE_SENT, given up and last checked the given intervals ago. */
    private static UUID givenUp(final UUID bulkId, final String park, final String givenUpAgo, final String checkedAgo) {
        final UUID hearing = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, failure_code, failure_detail,
                                                            command_correlation_id, given_up_at, give_up_check,
                                                            give_up_checked_at, updated_at, row_version)
                        VALUES (:b, :h, 'NOT_SHARED', 'SHARE_SENT', 1, 3, CAST(:targets AS jsonb),
                                'OUTCOME_NOT_CONFIRMED', CAST(:park AS text), :command, now() - %s, 'UNVERIFIED',
                                now() - %s, now() - interval '10 minutes', 5)""".formatted(givenUpAgo, checkedAgo))
                .param("b", bulkId).param("h", hearing).param("targets", TARGETS).param("park", park)
                .param("command", COMMAND).update();
        return hearing;
    }

    /** This batch's line for the offence (template line 0), shared on the day. */
    private static String ours(final UUID bulkId, final UUID hearing, final UUID offence) {
        return """
                {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "%s"}"""
                .formatted(ResultLineIds.lineId(bulkId, hearing, offence, 0), offence, DAY);
    }

    /** Another sharer's line for the offence, shared on the day. */
    private static String clerks(final UUID offence) {
        return """
                {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "%s", "delegatedPowers": {"userId": "%s"}}"""
                .formatted(UUID.randomUUID(), offence, DAY, CLERK);
    }

    private static String resultLines(final String... lines) {
        return "{\"resultLines\": [" + String.join(", ", lines) + "]}";
    }

    private static String sharePath(final UUID hearing) {
        return "/hearing-query-api/query/api/rest/hearing/hearings/" + hearing + "/" + DAY + "/share-results";
    }

    /** Hearing's share result for the hearing, answered only to the submitter. */
    private static void share(final UUID hearing, final int status, final String body) {
        WIREMOCK.stubFor(get(urlPathEqualTo(sharePath(hearing)))
                .withHeader("Accept", equalTo(SHARE_TYPE))
                .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json")
                        .withBody(body)));
    }

    private static void share(final UUID hearing, final String body) {
        share(hearing, 200, body);
    }

    private static void failing(final UUID hearing) {
        share(hearing, 503, "{}");
    }

    // ---------------------------------------------------------------- running and reading

    /** One run of the rig under a fresh lease, completed, sending no command; its counts. */
    private static RunCounts run(final Rig rig) {
        final RunLease lease = rig.lock().acquire().orElseThrow();
        try {
            assertThat(rig.runner().run(lease)).as("the run completes").isEqualTo(RunOutcome.COMPLETED);
        } finally {
            rig.lock().release(lease);
            client.sql("DELETE FROM bulk_job_lock").update();
        }
        assertThat(WIREMOCK.findAll(postRequestedFor(anyUrl()))).as("no POST reached any stub").isEmpty();
        return FINISHED.get();
    }

    private static RunCounts run() {
        return run(rig());
    }

    /** One run with the service's log events captured; the events. */
    private static List<ILoggingEvent> loggedRun(final Rig rig) {
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            run(rig);
            return capture.quietEvents();
        }
    }

    private static List<ILoggingEvent> lines(final List<ILoggingEvent> events, final String message) {
        return events.stream().filter(event -> message.equals(event.getFormattedMessage())).toList();
    }

    /** The one line naming the hearing. */
    private static ILoggingEvent lineFor(final List<ILoggingEvent> lines, final UUID hearing) {
        return lines.stream().filter(event -> hearing.toString().equals(event.getMDCPropertyMap().get("hearingId")))
                .reduce((first, second) -> {
                    throw new AssertionError("more than one line for the hearing");
                }).orElseThrow();
    }

    private static Map<String, Object> row(final UUID hearing) {
        return client.sql("""
                        SELECT status, step, failure_code, failure_detail, shared_by, shared_at, row_version,
                               give_up_check, given_up_at, give_up_checked_at,
                               updated_at > now() - interval '1 minute' AS updated_recently,
                               given_up_at > now() - interval '1 minute' AS given_up_recently
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    private static Instant instant(final UUID hearing, final String column) {
        final OffsetDateTime value = client.sql("SELECT " + column + " FROM bulk_resulting_hearing WHERE hearing_id = :h")
                .param("h", hearing).query(OffsetDateTime.class).optional().orElse(null);
        return value == null ? null : value.toInstant();
    }

    private static Map<String, Object> batchRow(final UUID bulkId) {
        return client.sql("SELECT status, done_count, failed_count FROM bulk_resulting WHERE bulk_id = :b")
                .param("b", bulkId).query().singleRow();
    }

    private static int reads(final UUID hearing) {
        return WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(sharePath(hearing)))).size();
    }

    /** The hearings read, oldest request first. */
    private static List<String> readOrder() {
        final List<ServeEvent> events = new ArrayList<>(WIREMOCK.getAllServeEvents());
        events.sort(Comparator.comparing(event -> event.getRequest().getLoggedDate()));
        return events.stream().map(event -> event.getRequest().getUrl().split("/")[7]).toList();
    }

    /** Moves every row's times back by the seconds given, as if that much time had passed. */
    private static void timePasses(final int seconds) {
        client.sql("""
                        UPDATE bulk_resulting_hearing
                           SET given_up_at = given_up_at - :s * interval '1 second',
                               give_up_checked_at = give_up_checked_at - :s * interval '1 second',
                               first_unconfirmed_at = first_unconfirmed_at - :s * interval '1 second',
                               last_unconfirmed_at = last_unconfirmed_at - :s * interval '1 second',
                               updated_at = updated_at - :s * interval '1 second'""")
                .param("s", seconds).update();
    }

    /** Asserts the row as seeded: UNCONFIRMED, its park kept, version 3, not updated. */
    private static void assertUnchanged(final UUID hearing, final String park) {
        final Map<String, Object> row = row(hearing);
        assertThat(row.get(STATUS)).as("still UNCONFIRMED").isEqualTo(STILL_UNCONFIRMED);
        assertThat(row.get(FAILURE_CODE)).as("park kept").isEqualTo(park);
        assertThat(row.get(ROW_VERSION)).as("row version kept").isEqualTo(3);
        assertThat(row.get(UPDATED)).as("updated_at kept").isEqualTo(false);
        assertThat(row.get(GIVEN_UP_AT)).as("not given up").isNull();
    }

    /** Asserts a NOT_SHARED give-up, verified or not, written now: given up and checked at one time, step kept. */
    private static void assertGivenUp(final UUID hearing, final String check, final String step) {
        final Map<String, Object> row = row(hearing);
        assertThat(row.get(STATUS)).as("status").isEqualTo(NOT_SHARED);
        assertThat(row.get(FAILURE_CODE)).as("failure code").isEqualTo(OUTCOME_NOT_CONFIRMED);
        assertThat(row.get(GIVE_UP_CHECK)).as("give-up check").isEqualTo(check);
        assertThat(row.get("given_up_recently")).as("given up now").isEqualTo(true);
        assertThat(instant(hearing, CHECKED_AT)).as("checked when given up").isEqualTo(instant(hearing, GIVEN_UP_AT));
        assertThat(row.get(STEP)).as("step kept").isEqualTo(step);
        assertThat(row.get(ROW_VERSION)).as("row version + 1").isEqualTo(4);
        assertThat(row.get(UPDATED)).as("updated_at = now()").isEqualTo(true);
        assertThat(row.get("shared_by")).as("no sharer").isNull();
    }

    // ---------------------------------------------------------------- scenarios

    @Test
    @DisplayName("US3 sc 1 and 3: past D, not shared: NOT_SHARED, verified; partly shared: unverified; the batch "
            + "rolled up; one WARN line and one hook call each, with no draft read")
    void rows_past_the_deadline_should_be_given_up_with_one_line_each() {
        batch(BULK);
        final UUID none = overdue(BULK, null);
        final UUID partly = overdue(BULK, null);
        share(none, resultLines());
        share(partly, resultLines(ours(BULK, partly, O1)));

        final List<ILoggingEvent> events = loggedRun(rig());

        assertGivenUp(none, VERIFIED, "SHARE_SENT");
        assertGivenUp(partly, UNVERIFIED, "SHARE_SENT");
        assertThat(row(none).get(FAILURE_DETAIL)).as("no park, no detail").isNull();
        assertThat(batchRow(BULK)).containsEntry(STATUS, "FAILED").containsEntry("failed_count", 2);
        final RunCounts counts = FINISHED.get();
        assertThat(counts.givenUpVerified()).as("verified").isEqualTo(1);
        assertThat(counts.givenUpUnverified()).as("unverified").isEqualTo(1);
        final BulkRef ref = new BulkRef(BULK, BULK);
        assertThat(GIVEN_UP).containsExactlyInAnyOrder(
                new GiveUpEvent(ref, none, Step.SHARE_SENT, 1, NOT_SHARED, OUTCOME_NOT_CONFIRMED, null, true, null,
                        false),
                new GiveUpEvent(ref, partly, Step.SHARE_SENT, 1, NOT_SHARED, OUTCOME_NOT_CONFIRMED, null, false,
                        null, false));
        final List<ILoggingEvent> givenUp = lines(events, GIVEN_UP_LINE);
        assertThat(givenUp).as("one WARN line per give-up").hasSize(2)
                .allSatisfy(event -> assertThat(event.getLevel()).isEqualTo(Level.WARN));
        assertThat(lineFor(givenUp, none).getMDCPropertyMap()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "bulkId", BULK.toString(), "hearingId", none.toString(), STEP, SHARE_TOKEN, "attempt", "1",
                "toStatus", NOT_SHARED, "failureCode", OUTCOME_NOT_CONFIRMED, GIVE_UP_VERIFIED, "true"));
        assertThat(lineFor(givenUp, partly).getMDCPropertyMap()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "bulkId", BULK.toString(), "hearingId", partly.toString(), STEP, SHARE_TOKEN, "attempt", "1",
                "toStatus", NOT_SHARED, "failureCode", OUTCOME_NOT_CONFIRMED, GIVE_UP_VERIFIED, "false"));
    }

    @Test
    @DisplayName("US3 sc 3: the line names the batchRef where the bulkId is withheld, and the park it held")
    void the_give_up_line_should_name_the_batch_ref_and_the_park() {
        batch(BULK_2, BATCH_REF);
        final UUID parked = overdue(BULK_2, CONFLICT_PENDING);
        failing(parked);

        final List<ILoggingEvent> events = loggedRun(rig());

        assertGivenUp(parked, UNVERIFIED, "SHARE_SENT");
        assertThat(row(parked).get(FAILURE_DETAIL)).as("the park kept in the detail").isEqualTo(CONFLICT_PENDING);
        assertThat(lines(events, GIVEN_UP_LINE)).singleElement().satisfies(event ->
                assertThat(event.getMDCPropertyMap()).containsExactlyInAnyOrderEntriesOf(Map.of(
                        "batchRef", BATCH_REF.toString(), "hearingId", parked.toString(), STEP, SHARE_TOKEN,
                        "attempt", "1", "toStatus", NOT_SHARED, "failureCode", OUTCOME_NOT_CONFIRMED,
                        PARKING_REASON, CONFLICT_PENDING, GIVE_UP_VERIFIED, "false")));
        assertThat(GIVEN_UP).singleElement().satisfies(event -> {
            assertThat(event.bulkRef()).isEqualTo(new BulkRef(BULK_2, BATCH_REF));
            assertThat(event.park()).isEqualTo(CONFLICT_PENDING);
        });
    }

    @Test
    @DisplayName("US3 sc 4: reads failing three seconds before D: unchanged; at D: given up unverified; a "
            + "10-minute budget gives up at 11 minutes, not at 9")
    void failing_reads_should_give_up_unverified_only_from_the_deadline() {
        batch(BULK);
        final UUID before = unconfirmed(BULK, null, "SHARE_SENT", "interval '1797 seconds'",
                "interval '1797 seconds'");
        final UUID at = unconfirmed(BULK, null, "SHARE_SENT", "interval '30 minutes'", "interval '30 minutes'");
        failing(before);
        failing(at);

        final RunCounts counts = run();

        assertUnchanged(before, null);
        assertGivenUp(at, UNVERIFIED, "SHARE_SENT");
        assertThat(counts.readsFailed()).as("both reads failed and counted").isEqualTo(2);

        final ReconcileSettings tenMinutes = new ReconcileSettings(SETTINGS.interval(), Duration.ofMinutes(10),
                SETTINGS.lockAtMostFor(), SETTINGS.lockAtLeastFor(), SETTINGS.runMargin(), SETTINGS.connectTimeout(),
                SETTINGS.readTimeout(), 1, 10, 50, SETTINGS.verificationPeriod(), EVENT_WAIT);
        final UUID nine = unconfirmed(BULK, null, "SHARE_SENT", "interval '9 minutes'", "interval '9 minutes'");
        final UUID eleven = unconfirmed(BULK, null, "SHARE_SENT", "interval '11 minutes'", "interval '11 minutes'");
        failing(nine);
        failing(eleven);

        run(rig(tenMinutes));

        assertUnchanged(nine, null);
        assertGivenUp(eleven, UNVERIFIED, "SHARE_SENT");
    }

    @Test
    @DisplayName("US3 sc 5: more overdue rows than a run can read: the unread stay UNCONFIRMED and are read first "
            + "next run; none given up without a read on the run that gives it up")
    void rows_not_read_should_stay_unconfirmed_and_be_read_first_next_run() {
        batch(BULK);
        final List<UUID> overdue = new ArrayList<>();
        for (int minutes = 45; minutes >= 41; minutes--) {
            final String age = "interval '%d minutes'".formatted(minutes);
            final UUID hearing = unconfirmed(BULK, null, "SHARE_SENT", age, age);
            share(hearing, resultLines());
            overdue.add(hearing);
        }
        final UUID recent = unconfirmed(BULK, null, "SHARE_SENT", "interval '5 minutes'", "interval '5 minutes'");
        share(recent, resultLines());
        // Each read moves the run's clock on 72 s: three reads leave 9 s before the cutoff, too little for a fourth.
        ADVANCE_PER_READ.set(Duration.ofSeconds(72).toNanos());

        final RunCounts first = run();

        for (final UUID hearing : overdue.subList(0, 3)) {
            assertGivenUp(hearing, VERIFIED, "SHARE_SENT");
            assertThat(reads(hearing)).as("read once on the run that gave it up").isEqualTo(1);
        }
        for (final UUID hearing : overdue.subList(3, 5)) {
            assertUnchanged(hearing, null);
            assertThat(reads(hearing)).as("not read").isZero();
        }
        assertThat(first.givenUpVerified()).isEqualTo(3);
        assertThat(first.carriedForward()).as("the three rows not read").isEqualTo(3);

        WIREMOCK.resetRequests();
        ADVANCE_PER_READ.set(0);
        final RunCounts second = run();

        assertThat(readOrder()).as("the rows not read last run read first").containsExactly(
                overdue.get(3).toString(), overdue.get(4).toString(), recent.toString());
        for (final UUID hearing : overdue.subList(3, 5)) {
            assertGivenUp(hearing, VERIFIED, "SHARE_SENT");
        }
        assertUnchanged(recent, null);
        assertThat(second.givenUpVerified()).isEqualTo(2);
    }

    @Test
    @DisplayName("US3 sc 6: a give-up at its save step writes no draft-ownership record")
    void a_give_up_at_the_save_step_should_write_no_ownership_record() {
        batch(BULK);
        final UUID saving = unconfirmed(BULK, null, "DRAFT_SENT", OVERDUE_AGE, OVERDUE_AGE);
        share(saving, resultLines());

        run();

        assertGivenUp(saving, VERIFIED, "DRAFT_SENT");
        assertThat(client.sql("SELECT count(*) FROM bulk_draft_owner").query(Integer.class).single())
                .as("no ownership record").isZero();
        assertThat(GIVEN_UP).singleElement().satisfies(event -> {
            assertThat(event.lastStep()).isEqualTo(Step.DRAFT_SENT);
            assertThat(event.draftRead()).as("no draft read").isFalse();
        });
    }

    @Test
    @DisplayName("US3 sc 7: an unverified give-up later read shared with this batch's lines: SUCCESS, CORRECTED, "
            + "the batch rolled up again; shared by others: VERIFIED; partly: still unverified, its check time moved")
    void an_unverified_give_up_should_be_corrected_verified_or_left_by_its_check() {
        batch(BULK);
        final UUID ours = overdue(BULK, null);
        final UUID others = overdue(BULK, null);
        final UUID partly = overdue(BULK, null);
        for (final UUID hearing : List.of(ours, others, partly)) {
            failing(hearing);
        }
        run();
        for (final UUID hearing : List.of(ours, others, partly)) {
            assertGivenUp(hearing, UNVERIFIED, "SHARE_SENT");
        }
        assertThat(batchRow(BULK)).containsEntry(STATUS, "FAILED").containsEntry("failed_count", 3);
        final Instant givenUpAt = instant(ours, GIVEN_UP_AT);
        final Instant partlyChecked = instant(partly, CHECKED_AT);
        WIREMOCK.resetAll();
        share(ours, resultLines(ours(BULK, ours, O1), ours(BULK, ours, O2)));
        share(others, resultLines(clerks(O1), clerks(O2)));
        share(partly, resultLines(ours(BULK, partly, O1)));

        final List<ILoggingEvent> events = loggedRun(rig());

        final Map<String, Object> corrected = row(ours);
        assertThat(corrected.get(STATUS)).isEqualTo("SUCCESS");
        assertThat(corrected.get(FAILURE_CODE)).isNull();
        assertThat(corrected.get(FAILURE_DETAIL)).isNull();
        assertThat(corrected.get("shared_by")).isEqualTo(SUBMITTER);
        assertThat(instant(ours, "shared_at")).as("the start of the day").isEqualTo(DAY_START);
        assertThat(corrected.get(GIVE_UP_CHECK)).isEqualTo("CORRECTED");
        assertThat(instant(ours, GIVEN_UP_AT)).as("given_up_at kept").isEqualTo(givenUpAt);
        assertThat(corrected.get(ROW_VERSION)).isEqualTo(5);
        assertThat(row(others).get(STATUS)).isEqualTo(NOT_SHARED);
        assertThat(row(others).get(GIVE_UP_CHECK)).isEqualTo(VERIFIED);
        assertThat(row(partly).get(GIVE_UP_CHECK)).isEqualTo(UNVERIFIED);
        assertThat(instant(partly, CHECKED_AT)).as("check time moved").isAfter(partlyChecked);
        assertThat(batchRow(BULK)).as("rolled up again").containsEntry(STATUS, "PARTIAL")
                .containsEntry("done_count", 1).containsEntry("failed_count", 2);
        final RunCounts counts = FINISHED.get();
        assertThat(counts.checksMade()).isEqualTo(3);
        assertThat(counts.corrected()).isEqualTo(1);
        assertThat(counts.verified()).isEqualTo(1);
        assertThat(CORRECTED).containsExactly(new CorrectionEvent(new BulkRef(BULK, BULK), ours, NOT_SHARED, "SUCCESS",
                Step.SHARE_SENT, 1, null));
        assertThat(lines(events, CORRECTED_LINE)).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.INFO);
            assertThat(event.getMDCPropertyMap()).containsExactlyInAnyOrderEntriesOf(Map.of("bulkId", BULK.toString(),
                    "hearingId", ours.toString(), "fromStatus", NOT_SHARED, "toStatus", "SUCCESS"));
        });
    }

    @Test
    @DisplayName("US3 sc 9: an unverified give-up past its verification period: EXPIRED, not read, one WARN line; "
            + "never read again")
    void a_give_up_past_its_period_should_expire_unread() {
        batch(BULK);
        final UUID stale = givenUp(BULK, CONFLICT_PENDING, "interval '25 hours'", "interval '1 hour'");
        failing(stale);

        final List<ILoggingEvent> events = loggedRun(rig());

        assertThat(row(stale).get(STATUS)).isEqualTo(NOT_SHARED);
        assertThat(row(stale).get(GIVE_UP_CHECK)).isEqualTo("EXPIRED");
        assertThat(reads(stale)).as("not read").isZero();
        assertThat(FINISHED.get().expired()).isEqualTo(1);
        assertThat(EXPIRED).containsExactly(new ExpiryEvent(new BulkRef(BULK, BULK), stale, Step.SHARE_SENT, 1, null,
                OUTCOME_NOT_CONFIRMED, CONFLICT_PENDING));
        assertThat(lines(events, EXPIRED_LINE)).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getMDCPropertyMap()).containsExactlyInAnyOrderEntriesOf(Map.of("bulkId", BULK.toString(),
                    "hearingId", stale.toString(), STEP, SHARE_TOKEN, PARKING_REASON, CONFLICT_PENDING));
        });

        final RunCounts again = run();

        assertThat(reads(stale)).as("never read").isZero();
        assertThat(again.expired()).as("expired once").isZero();
        assertThat(again.checksMade()).isZero();
    }

    @Test
    @DisplayName("US3 sc 10: ALL_TARGETS_SHARED_PENDING past D, not shared, partly, failed or refused: "
            + "SHARED_ELSEWHERE (UNATTRIBUTED), no sharer, no check, done in the roll-up")
    void an_all_targets_shared_pending_row_should_give_up_unattributed() {
        batch(BULK);
        final UUID none = overdue(BULK, ALL_TARGETS_SHARED_PENDING);
        final UUID partly = overdue(BULK, ALL_TARGETS_SHARED_PENDING);
        final UUID failed = overdue(BULK, ALL_TARGETS_SHARED_PENDING);
        final UUID refused = overdue(BULK, ALL_TARGETS_SHARED_PENDING);
        share(none, resultLines());
        share(partly, resultLines(ours(BULK, partly, O1)));
        failing(failed);
        share(refused, 403, "{}");

        final List<ILoggingEvent> events = loggedRun(rig());

        for (final UUID hearing : List.of(none, partly, failed, refused)) {
            final Map<String, Object> row = row(hearing);
            assertThat(row.get(STATUS)).as("status").isEqualTo("SHARED_ELSEWHERE");
            assertThat(row.get(FAILURE_CODE)).isEqualTo("UNATTRIBUTED");
            assertThat(row.get(FAILURE_DETAIL)).as("the park kept in the detail").isEqualTo(ALL_TARGETS_SHARED_PENDING);
            assertThat(row.get("shared_by")).isNull();
            assertThat(row.get("shared_at")).isNull();
            assertThat(row.get(GIVE_UP_CHECK)).as("no check").isNull();
            assertThat(row.get(CHECKED_AT)).as("never checked").isNull();
            assertThat(row.get("given_up_recently")).isEqualTo(true);
            assertThat(row.get(ROW_VERSION)).isEqualTo(4);
        }
        assertThat(batchRow(BULK)).containsEntry(STATUS, "COMPLETED").containsEntry("done_count", 4);
        assertThat(FINISHED.get().givenUpUnverified()).isEqualTo(4);
        assertThat(GIVEN_UP).hasSize(4).allSatisfy(event -> {
            assertThat(event.resultingStatus()).isEqualTo("SHARED_ELSEWHERE");
            assertThat(event.failureCode()).isEqualTo("UNATTRIBUTED");
            assertThat(event.park()).isEqualTo(ALL_TARGETS_SHARED_PENDING);
            assertThat(event.verified()).isNull();
            assertThat(event.draftRead()).isFalse();
        });
        assertThat(lines(events, GIVEN_UP_LINE)).hasSize(4).allSatisfy(event ->
                assertThat(event.getMDCPropertyMap()).containsEntry("toStatus", "SHARED_ELSEWHERE")
                        .containsEntry("failureCode", "UNATTRIBUTED")
                        .containsEntry(PARKING_REASON, ALL_TARGETS_SHARED_PENDING)
                        .doesNotContainKey(GIVE_UP_VERIFIED));
    }

    @Test
    @DisplayName("FR-018a: a row waiting for its resent save, past its budget but within the settle delay of its "
            + "last UNCONFIRMED, is neither given up nor CONFLICT; an IN_PROGRESS row at READ is not read")
    void a_row_waiting_for_its_resent_save_should_wait_the_settle_delay_again() {
        batch(BULK);
        final String longAgo = "interval '40 minutes'";
        final String lately = "interval '30 seconds'";
        final UUID saving = unconfirmed(BULK, null, "DRAFT_SENT", longAgo, lately);
        final UUID parkedFailing = unconfirmed(BULK, CONFLICT_PENDING, "DRAFT_SENT", longAgo, lately);
        final UUID parkedNotShared = unconfirmed(BULK, CONFLICT_PENDING, "DRAFT_SENT", longAgo, lately);
        share(saving, resultLines());
        failing(parkedFailing);
        share(parkedNotShared, resultLines());
        final UUID resending = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, first_unconfirmed_at, last_unconfirmed_at,
                                                            resumed_at, updated_at, row_version)
                        VALUES (:b, :h, 'IN_PROGRESS', 'READ', 2, 3, CAST(:targets AS jsonb),
                                now() - interval '40 minutes', now() - interval '35 minutes', now(), now(), 3)""")
                .param("b", BULK).param("h", resending).param("targets", TARGETS).update();

        run();

        assertUnchanged(saving, null);
        assertUnchanged(parkedFailing, CONFLICT_PENDING);
        assertUnchanged(parkedNotShared, CONFLICT_PENDING);
        assertThat(row(resending).get(STATUS)).isEqualTo("IN_PROGRESS");
        assertThat(reads(resending)).as("not read").isZero();
        assertThat(GIVEN_UP).isEmpty();
    }

    @Test
    @DisplayName("US3 sc 11: at the supported backlog (R x the maximum) and an overdue backlog larger than a run "
            + "can read, every give-up is checked within its period and each run still reaches UNCONFIRMED rows")
    void every_give_up_should_be_checked_within_its_period_at_the_supported_backlog() {
        final Saturated saturated = saturate(12, ReconcileGiveUpIT::failing);

        for (int run = 1; run <= 3; run++) {
            final RunCounts counts = run(saturated.rig());
            assertThat(counts.checksMade()).as("run %d: the reserved checks", run).isEqualTo(4);
            assertThat(counts.givenUpVerified()).as("run %d: UNCONFIRMED rows still reached", run).isEqualTo(2);
            assertThat(counts.expired()).as("run %d: none expired", run).isZero();
            timePasses(SATURATED_STEP_SECONDS);
        }

        for (final UUID hearing : saturated.giveUps()) {
            assertThat(reads(hearing)).as("checked once within its period").isEqualTo(1);
            assertThat(row(hearing).get(GIVE_UP_CHECK)).isEqualTo(UNVERIFIED);
        }
    }

    @Test
    @DisplayName("US3 sc 11: at the supported backlog with every check verifying its give-up, so that fewer are "
            + "unverified on each run, every give-up is still checked within its period")
    void every_give_up_should_be_checked_within_its_period_when_the_checks_verify() {
        final Saturated saturated = saturate(12, hearing -> share(hearing, resultLines()));

        for (int run = 1; run <= 3; run++) {
            final RunCounts counts = run(saturated.rig());
            assertThat(counts.givenUpVerified()).as("run %d: UNCONFIRMED rows still reached", run).isPositive();
            assertThat(counts.expired()).as("run %d: none expired", run).isZero();
            timePasses(SATURATED_STEP_SECONDS);
        }

        assertThat(saturated.giveUps().stream().filter(hearing -> reads(hearing) == 0).toList())
                .as("give-ups never read in their period").isEmpty();
        for (final UUID hearing : saturated.giveUps()) {
            assertThat(reads(hearing)).as("checked once within its period").isEqualTo(1);
            assertThat(row(hearing).get(GIVE_UP_CHECK)).isEqualTo(VERIFIED);
        }
    }

    @Test
    @DisplayName("US3 sc 11: beyond the supported backlog, the give-ups not reached in their period expire "
            + "unverified at its end, each with its WARN line")
    void give_ups_beyond_the_supported_backlog_should_expire_with_their_line() {
        final Saturated saturated = saturate(16, ReconcileGiveUpIT::failing);

        for (int run = 1; run <= 3; run++) {
            assertThat(run(saturated.rig()).checksMade()).as("run %d: the most checks a run", run).isEqualTo(4);
            timePasses(SATURATED_STEP_SECONDS);
        }
        final List<UUID> unreached = saturated.giveUps().stream().filter(hearing -> reads(hearing) == 0).toList();
        assertThat(unreached).as("four never reached").hasSize(4);

        final List<ILoggingEvent> events = loggedRun(saturated.rig());

        for (final UUID hearing : saturated.giveUps()) {
            assertThat(row(hearing).get(GIVE_UP_CHECK)).as("expired at its period end").isEqualTo("EXPIRED");
        }
        for (final UUID hearing : unreached) {
            assertThat(reads(hearing)).as("never read").isZero();
        }
        assertThat(lines(events, EXPIRED_LINE).stream().map(event -> event.getMDCPropertyMap().get("hearingId"))
                .toList()).as("a WARN line for each unreached give-up")
                .containsAll(unreached.stream().map(UUID::toString).toList());
    }

    @Test
    @DisplayName("The give-up's compare-and-set re-checks D on the database clock and the park it was decided for")
    void the_give_up_write_should_recheck_the_deadline_and_the_park() {
        batch(BULK);
        final UUID early = unconfirmed(BULK, null, "SHARE_SENT", "interval '5 minutes'", "interval '5 minutes'");
        final UUID parked = overdue(BULK, ALL_TARGETS_SHARED_PENDING);
        final UUID unparked = overdue(BULK, null);
        final Rig rig = rig();
        final Map<UUID, UnconfirmedRow> read = new HashMap<>();
        rig.store().unconfirmed().forEach(row -> read.put(row.hearingId(), row));
        final RowDecision.GiveUp notShared = new RowDecision.GiveUp(ReconcileStatus.NOT_SHARED,
                ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.VERIFIED);
        final RowDecision.GiveUp unattributed = new RowDecision.GiveUp(ReconcileStatus.SHARED_ELSEWHERE,
                ReconcileFailureCode.UNATTRIBUTED, null);
        final List<ILoggingEvent> events;
        final RunLease lease = rig.lock().acquire().orElseThrow();
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            assertThat(rig.store().giveUp(lease, read.get(early), notShared, new Recording()))
                    .as("before D: lost").isFalse();
            assertThat(rig.store().giveUp(lease, read.get(parked), notShared, new Recording()))
                    .as("NOT_SHARED for an ALL_TARGETS_SHARED_PENDING park: lost").isFalse();
            assertThat(rig.store().giveUp(lease, read.get(unparked), unattributed, new Recording()))
                    .as("UNATTRIBUTED for a row not parked: lost").isFalse();
            events = capture.quietEvents();
        } finally {
            rig.lock().release(lease);
        }

        assertUnchanged(early, null);
        assertUnchanged(parked, ALL_TARGETS_SHARED_PENDING);
        assertUnchanged(unparked, null);
        assertThat(GIVEN_UP).as("no hook call for a lost give-up").isEmpty();
        assertNoGiveUpLine(events);
    }

    @Test
    @DisplayName("A check, correction or expiry loses to a late success that made the give-up SUCCESS first")
    void a_check_correction_or_expiry_should_lose_to_a_late_success() {
        batch(BULK);
        final UUID hearing = givenUp(BULK, null, "interval '25 hours'", "interval '1 hour'");
        final Rig rig = rig();
        final GiveUpCheckRow read = rig.store().expiredGiveUps().getFirst();
        client.sql("UPDATE bulk_resulting_hearing SET status = 'SUCCESS' WHERE hearing_id = :h")
                .param("h", hearing).update();
        final List<ILoggingEvent> events;
        final RunLease lease = rig.lock().acquire().orElseThrow();
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            assertThat(rig.store().recordCheck(lease, read, new RowDecision.CheckOutcome(GiveUpCheck.VERIFIED, null,
                    null), new Recording())).as("check").isFalse();
            assertThat(rig.store().correct(lease, read, new RowDecision.CheckOutcome(GiveUpCheck.CORRECTED, SUBMITTER,
                    DAY_START), new Recording())).as("correction").isFalse();
            assertThat(rig.store().expire(lease, read, new Recording())).as("expiry").isFalse();
            events = capture.quietEvents();
        } finally {
            rig.lock().release(lease);
        }

        final Map<String, Object> row = row(hearing);
        assertThat(row.get(STATUS)).as("the late success kept").isEqualTo("SUCCESS");
        assertThat(row.get(GIVE_UP_CHECK)).isEqualTo(UNVERIFIED);
        assertThat(row.get(ROW_VERSION)).isEqualTo(5);
        assertThat(CORRECTED).isEmpty();
        assertThat(EXPIRED).isEmpty();
        assertNoGiveUpLine(events);
    }

    /** Asserts that none of the give-up, correction and expiry lines was written. */
    private static void assertNoGiveUpLine(final List<ILoggingEvent> events) {
        assertThat(events).as("no give-up, correction or expiry line").noneMatch(event ->
                List.of(GIVEN_UP_LINE, CORRECTED_LINE, EXPIRED_LINE).contains(event.getFormattedMessage()));
    }

    // ---------------------------------------------------------------- the store's writes ended by the fence

    /** Refuses every update of the table, with SQLSTATE P0001, while the writes run. */
    private static void refusingUpdatesOf(final String table, final Runnable writes) {
        client.sql("""
                CREATE FUNCTION refuse_update() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'synthetic refusal' USING ERRCODE = 'P0001';
                END $$""").update();
        client.sql("CREATE TRIGGER refuse_update BEFORE UPDATE ON " + table
                + " FOR EACH ROW EXECUTE FUNCTION refuse_update()").update();
        try {
            writes.run();
        } finally {
            client.sql("DROP TRIGGER refuse_update ON " + table).update();
            client.sql("DROP FUNCTION refuse_update()").update();
        }
    }

    /** Asserts the seeded give-up as it was: NOT_SHARED, unverified, version 5, not updated, its check time kept. */
    private static void assertGiveUpUnchanged(final UUID hearing, final Instant checkedAt) {
        final Map<String, Object> row = row(hearing);
        assertThat(row.get(STATUS)).as("still NOT_SHARED").isEqualTo(NOT_SHARED);
        assertThat(row.get(GIVE_UP_CHECK)).as("still unverified").isEqualTo(UNVERIFIED);
        assertThat(row.get(ROW_VERSION)).as("row version kept").isEqualTo(5);
        assertThat(row.get(UPDATED)).as("updated_at kept").isEqualTo(false);
        assertThat(instant(hearing, CHECKED_AT)).as("check time kept").isEqualTo(checkedAt);
    }

    /** Asserts that nothing of a write the fence ended was told or logged, and the batch was not rolled up. */
    private static void assertNothingToldOrLogged(final List<ILoggingEvent> events) {
        assertThat(GIVEN_UP).as("no give-up hook call").isEmpty();
        assertThat(CORRECTED).as("no correction hook call").isEmpty();
        assertThat(EXPIRED).as("no expiry hook call").isEmpty();
        assertNoGiveUpLine(events);
        assertThat(batchRow(BULK)).as("batch not rolled up").containsEntry(STATUS, "IN_PROGRESS")
                .containsEntry("done_count", 0).containsEntry("failed_count", 0);
    }

    @Test
    @DisplayName("A give-up, check, correction or expiry with its lease taken over before the change: cut off "
            + "(LEASE_LOST), nothing written, told or logged")
    void writes_with_their_lease_lost_should_be_cut_off_and_write_nothing() {
        batch(BULK);
        final UUID overdue = overdue(BULK, null);
        final UUID givenUp = givenUp(BULK, null, "interval '25 hours'", "interval '1 hour'");
        final Instant checkedAt = instant(givenUp, CHECKED_AT);
        final Rig rig = rig();
        final UnconfirmedRow unconfirmed = rig.store().unconfirmed().getFirst();
        final GiveUpCheckRow check = rig.store().expiredGiveUps().getFirst();
        final String cutOff = "Reconcile change cut off: LEASE_LOST";
        final List<ILoggingEvent> events;
        final RunLease lease = rig.lock().acquire().orElseThrow();
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            client.sql("UPDATE bulk_job_lock SET locked_by = 'another-instance'").update();
            assertThatThrownBy(() -> rig.store().giveUp(lease, unconfirmed, new RowDecision.GiveUp(
                    ReconcileStatus.NOT_SHARED, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.VERIFIED),
                    new Recording())).as("give-up").isExactlyInstanceOf(RunCutOffException.class).hasMessage(cutOff);
            assertThatThrownBy(() -> rig.store().recordCheck(lease, check, new RowDecision.CheckOutcome(
                    GiveUpCheck.VERIFIED, null, null), new Recording())).as("check")
                    .isExactlyInstanceOf(RunCutOffException.class).hasMessage(cutOff);
            assertThatThrownBy(() -> rig.store().correct(lease, check, new RowDecision.CheckOutcome(
                    GiveUpCheck.CORRECTED, SUBMITTER, DAY_START), new Recording())).as("correction")
                    .isExactlyInstanceOf(RunCutOffException.class).hasMessage(cutOff);
            assertThatThrownBy(() -> rig.store().expire(lease, check, new Recording())).as("expiry")
                    .isExactlyInstanceOf(RunCutOffException.class).hasMessage(cutOff);
            events = capture.quietEvents();
        } finally {
            client.sql("DELETE FROM bulk_job_lock").update();
        }

        assertUnchanged(overdue, null);
        assertGiveUpUnchanged(givenUp, checkedAt);
        assertNothingToldOrLogged(events);
    }

    @Test
    @DisplayName("A give-up or correction whose roll-up the database refuses, and a check or expiry whose change it "
            + "refuses: failed with that SQLSTATE, nothing written, told or logged")
    void writes_refused_by_the_database_should_fail_and_write_nothing() {
        batch(BULK);
        final UUID overdue = overdue(BULK, null);
        final UUID givenUp = givenUp(BULK, null, "interval '25 hours'", "interval '1 hour'");
        final Instant checkedAt = instant(givenUp, CHECKED_AT);
        final Rig rig = rig();
        final UnconfirmedRow unconfirmed = rig.store().unconfirmed().getFirst();
        final GiveUpCheckRow check = rig.store().expiredGiveUps().getFirst();
        final String failed = "Reconcile change failed: sqlState=P0001";
        final List<ILoggingEvent> events;
        final RunLease lease = rig.lock().acquire().orElseThrow();
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            refusingUpdatesOf("bulk_resulting", () -> {
                assertThatThrownBy(() -> rig.store().giveUp(lease, unconfirmed, new RowDecision.GiveUp(
                        ReconcileStatus.NOT_SHARED, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.VERIFIED),
                        new Recording())).as("give-up, its roll-up refused")
                        .isExactlyInstanceOf(RunFailedException.class).hasMessage(failed);
                assertThatThrownBy(() -> rig.store().correct(lease, check, new RowDecision.CheckOutcome(
                        GiveUpCheck.CORRECTED, SUBMITTER, DAY_START), new Recording()))
                        .as("correction, its roll-up refused")
                        .isExactlyInstanceOf(RunFailedException.class).hasMessage(failed);
            });
            refusingUpdatesOf("bulk_resulting_hearing", () -> {
                assertThatThrownBy(() -> rig.store().recordCheck(lease, check, new RowDecision.CheckOutcome(
                        GiveUpCheck.VERIFIED, null, null), new Recording())).as("check refused")
                        .isExactlyInstanceOf(RunFailedException.class).hasMessage(failed);
                assertThatThrownBy(() -> rig.store().expire(lease, check, new Recording())).as("expiry refused")
                        .isExactlyInstanceOf(RunFailedException.class).hasMessage(failed);
            });
            events = capture.quietEvents();
        } finally {
            rig.lock().release(lease);
            client.sql("DELETE FROM bulk_job_lock").update();
        }

        assertUnchanged(overdue, null);
        assertGiveUpUnchanged(givenUp, checkedAt);
        assertNothingToldOrLogged(events);
    }

    /** One of the store's writes, called under the lease. */
    @FunctionalInterface
    private interface FencedWrite {
        boolean write(JdbcReconcileStore store, RunLease lease);
    }

    /** A named write. */
    private record NamedWrite(String name, FencedWrite write) {
    }

    /**
     * A fence whose commit starts past the lease's cutoff: after the change's last statement it waits in a
     * statement until half a second before the cutoff, then idles until 800 ms after it. Most of the wait is
     * spent in a statement so that the idle wait stays inside the idle-in-transaction timeout and the commit,
     * refused with BR001, is what ends the change.
     */
    private static final class LateCommitFence extends RunFence {

        private final long cutoffNanos;

        private LateCommitFence(final long cutoffNanos) {
            super(client, ReconcileConfiguration.fenceTransactions(transactionManager), System::nanoTime);
            this.cutoffNanos = cutoffNanos;
        }

        @Override
        protected void pauseAt(final PausePoint point) {
            final long inStatementMillis = Math.max(0L, (cutoffNanos - System.nanoTime()) / 1_000_000L - 500L);
            client.sql("SELECT pg_sleep(:seconds)").param("seconds", inStatementMillis / 1000.0).query().listOfRows();
            final long idle = cutoffNanos + Duration.ofMillis(800).toNanos() - System.nanoTime();
            if (idle > 0) {
                try {
                    TimeUnit.NANOSECONDS.sleep(idle);
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
        }
    }

    /** Runs the write under a fresh short lease over a store whose fence commits past the cutoff; the events. */
    private static List<ILoggingEvent> refusedAtCommit(final NamedWrite named) {
        final JdbcRunLock lock = new JdbcRunLock(client, Duration.ofSeconds(6), Duration.ofMillis(1),
                Duration.ofSeconds(2), "give-up-it", System::nanoTime);
        final RunLease lease = lock.acquire().orElseThrow();
        final JdbcReconcileStore store = new JdbcReconcileStore(client, new TransactionTemplate(transactionManager),
                SETTINGS.giveUpBudget(), SETTINGS.eventWait(), SETTINGS.verificationPeriod(), IDLE_LIMIT,
                Duration.ofSeconds(5), new LateCommitFence(lease.cutoffNanos()), new NoOpPipelineObserver(), 10);
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            assertThatThrownBy(() -> named.write().write(store, lease)).as(named.name())
                    .isExactlyInstanceOf(RunCutOffException.class)
                    .hasMessage("Reconcile change cut off: COMMIT_REFUSED");
            return capture.quietEvents();
        } finally {
            client.sql("DELETE FROM bulk_job_lock").update();
        }
    }

    @Test
    @DisplayName("A give-up, check, correction or expiry whose commit is refused after the change has run (BR001, "
            + "past the cutoff): cut off (COMMIT_REFUSED), nothing written and no line")
    void writes_whose_commit_is_refused_should_be_cut_off_and_write_no_line() {
        batch(BULK);
        final UUID overdue = overdue(BULK, null);
        final UUID givenUp = givenUp(BULK, null, "interval '25 hours'", "interval '1 hour'");
        final Instant checkedAt = instant(givenUp, CHECKED_AT);
        final UnconfirmedRow unconfirmed = rig().store().unconfirmed().getFirst();
        final GiveUpCheckRow check = rig().store().expiredGiveUps().getFirst();
        final List<NamedWrite> writes = List.of(
                new NamedWrite("give-up", (store, lease) -> store.giveUp(lease, unconfirmed, new RowDecision.GiveUp(
                        ReconcileStatus.NOT_SHARED, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.VERIFIED),
                        new Recording())),
                new NamedWrite("check", (store, lease) -> store.recordCheck(lease, check,
                        new RowDecision.CheckOutcome(GiveUpCheck.VERIFIED, null, null), new Recording())),
                new NamedWrite("correction", (store, lease) -> store.correct(lease, check,
                        new RowDecision.CheckOutcome(GiveUpCheck.CORRECTED, SUBMITTER, DAY_START), new Recording())),
                new NamedWrite("expiry", (store, lease) -> store.expire(lease, check, new Recording())));

        for (final NamedWrite named : writes) {
            final List<ILoggingEvent> events = refusedAtCommit(named);

            assertNoGiveUpLine(events);
            assertUnchanged(overdue, null);
            assertGiveUpUnchanged(givenUp, checkedAt);
            assertThat(batchRow(BULK)).as("batch not rolled up").containsEntry(STATUS, "IN_PROGRESS")
                    .containsEntry("done_count", 0).containsEntry("failed_count", 0);
        }
        // The hooks are told inside the transaction whose commit is refused; the hook bean defers what it is
        // told until the commit (007), so a recording hook's calls are not asserted here.
    }

    // ---------------------------------------------------------------- the command reference and the step token

    /** Sets the row's step, and the correlation id of its last command, over two defendants read. */
    private static void lastCommand(final UUID hearing, final String step, final String correlationId) {
        client.sql("""
                        UPDATE bulk_resulting_hearing SET step = :step, command_correlation_id = :id,
                               read_targets = CAST(:targets AS jsonb) WHERE hearing_id = :h""")
                .param("step", step).param("id", correlationId).param("targets", TWO_DEFENDANTS).param("h", hearing)
                .update();
    }

    /** The start of a real correlation id of the row's first attempt: a save, attendance or share token follows. */
    private static String commandOf(final UUID batch, final UUID hearing) {
        return batch + ":" + hearing + ":" + DAY + ":1:";
    }

    /** One row given up, one corrected and one expired in the next run. */
    private static List<UUID> oneOfEachEvent(final UUID bulkId) {
        final UUID overdue = overdue(bulkId, null);
        final UUID shared = givenUp(bulkId, null, "interval '2 hours'", "interval '1 hour'");
        final UUID stale = givenUp(bulkId, null, "interval '25 hours'", "interval '1 hour'");
        share(overdue, resultLines());
        share(shared, resultLines(ours(bulkId, shared, O1), ours(bulkId, shared, O2)));
        return List.of(overdue, shared, stale);
    }

    /** The command reference each event was given, by hearing. */
    private static Map<UUID, String> references() {
        final Map<UUID, String> references = new HashMap<>();
        GIVEN_UP.forEach(event -> references.put(event.hearingId(), event.lastCommandReference()));
        CORRECTED.forEach(event -> references.put(event.hearingId(), event.lastCommandReference()));
        EXPIRED.forEach(event -> references.put(event.hearingId(), event.lastCommandReference()));
        return references;
    }

    /** Every event as text, less its {@link BulkRef}, which names a withheld bulkId beside what to log for it. */
    private static List<String> eventValues() {
        final List<String> values = new ArrayList<>();
        GIVEN_UP.forEach(event -> values.add(event.toString().replace(event.bulkRef().toString(), "")));
        CORRECTED.forEach(event -> values.add(event.toString().replace(event.bulkRef().toString(), "")));
        EXPIRED.forEach(event -> values.add(event.toString().replace(event.bulkRef().toString(), "")));
        return values;
    }

    @Test
    @DisplayName("004 FR-043: each event's command reference names an attendance's defendant by its position and a "
            + "withheld batch by its batchRef; a save or share of a batch shown has none")
    void events_should_carry_the_checked_command_reference() {
        batch(BULK);
        batch(BULK_2, BATCH_REF);
        final Map<UUID, String> expected = new HashMap<>();
        for (final UUID bulkId : List.of(BULK, BULK_2)) {
            for (final UUID hearing : oneOfEachEvent(bulkId)) {
                lastCommand(hearing, "ATTENDANCE_SENT", commandOf(bulkId, hearing) + "att:" + DEFENDANT_2);
                expected.put(hearing, commandOf(bulkId.equals(BULK_2) ? BATCH_REF : BULK, hearing) + "att:2");
            }
            for (final UUID hearing : oneOfEachEvent(bulkId)) {
                lastCommand(hearing, "SHARE_SENT", commandOf(bulkId, hearing) + "share");
                expected.put(hearing, bulkId.equals(BULK_2) ? commandOf(BATCH_REF, hearing) + "share" : null);
            }
            for (final UUID hearing : oneOfEachEvent(bulkId)) {
                lastCommand(hearing, "DRAFT_SENT", commandOf(bulkId, hearing) + "save");
                expected.put(hearing, bulkId.equals(BULK_2) ? commandOf(BATCH_REF, hearing) + "save" : null);
            }
        }

        run();

        assertThat(List.of(GIVEN_UP.size(), CORRECTED.size(), EXPIRED.size())).as("six of each event")
                .containsExactly(6, 6, 6);
        assertThat(references()).isEqualTo(expected);
        assertThat(eventValues()).as("no defendant id and no withheld bulkId").hasSize(18).noneMatch(value ->
                value.contains(DEFENDANT.toString()) || value.contains(DEFENDANT_2.toString())
                        || value.contains(BULK_2.toString()));
    }

    @Test
    @DisplayName("No command reference, and the change still made: an id that cannot be parsed, a defendant not among "
            + "those read, a step that does not show the command sent")
    void events_should_carry_no_reference_that_cannot_be_checked() {
        batch(BULK_2, BATCH_REF);
        final List<UUID> hearings = new ArrayList<>();
        for (final UUID hearing : oneOfEachEvent(BULK_2)) {
            lastCommand(hearing, "ATTENDANCE_SENT", commandOf(BULK_2, hearing) + "att:not-a-defendant");
            hearings.add(hearing);
        }
        for (final UUID hearing : oneOfEachEvent(BULK_2)) {
            lastCommand(hearing, "ATTENDANCE_SENT", commandOf(BULK_2, hearing) + "att:" + CLERK);
            hearings.add(hearing);
        }
        for (final UUID hearing : oneOfEachEvent(BULK_2)) {
            lastCommand(hearing, "DRAFT_SAVED", commandOf(BULK_2, hearing) + "save");
            hearings.add(hearing);
        }

        run();

        assertThat(List.of(GIVEN_UP.size(), CORRECTED.size(), EXPIRED.size())).as("every change made and told")
                .containsExactly(3, 3, 3);
        assertThat(references()).containsOnlyKeys(hearings);
        assertThat(references().values()).as("no reference").containsOnlyNulls();
    }

    @Test
    @DisplayName("A give-up of a row with no step is written, with no command reference and no step in its line")
    void a_give_up_with_no_step_should_be_written() {
        batch(BULK_2, BATCH_REF);
        final UUID hearing = overdue(BULK_2, null);
        lastCommand(hearing, null, commandOf(BULK_2, hearing) + "share");
        share(hearing, resultLines());

        final List<ILoggingEvent> events = loggedRun(rig());

        assertGivenUp(hearing, VERIFIED, null);
        assertThat(references()).containsOnlyKeys(hearing).containsEntry(hearing, null);
        assertThat(lineFor(lines(events, GIVEN_UP_LINE), hearing).getMDCPropertyMap()).doesNotContainKey(STEP);
    }

    @Test
    @DisplayName("A correction and an expiry of a give-up with no step are written, with no command reference")
    void a_correction_and_an_expiry_with_no_step_should_be_written() {
        batch(BULK_2, BATCH_REF);
        final List<UUID> hearings = oneOfEachEvent(BULK_2);
        hearings.forEach(hearing -> lastCommand(hearing, null, commandOf(BULK_2, hearing) + "share"));

        run();

        assertThat(List.of(GIVEN_UP.size(), CORRECTED.size(), EXPIRED.size())).as("every change made and told")
                .containsExactly(1, 1, 1);
        assertThat(references()).containsOnlyKeys(hearings);
        assertThat(references().values()).as("no reference").containsOnlyNulls();
    }

    @Test
    @DisplayName("The give-up and expiry lines name the step as 007's telemetry contract does")
    void lines_should_name_the_step_by_its_token() {
        batch(BULK);
        final Map<UUID, String> givenUp = new HashMap<>();
        final Map<UUID, String> expired = new HashMap<>();
        final Map<String, String> tokens = Map.of("READ", "read", "DRAFT_SENT", "save", "DRAFT_SAVED", "save",
                "ATTENDANCE_SENT", "att", "SHARE_SENT", SHARE_TOKEN);
        tokens.forEach((step, token) -> {
            final UUID overdue = overdue(BULK, null);
            final UUID stale = givenUp(BULK, null, "interval '25 hours'", "interval '1 hour'");
            share(overdue, resultLines());
            lastCommand(overdue, step, COMMAND);
            lastCommand(stale, step, COMMAND);
            givenUp.put(overdue, token);
            expired.put(stale, token);
        });

        final List<ILoggingEvent> events = loggedRun(rig());

        givenUp.forEach((hearing, token) -> assertThat(lineFor(lines(events, GIVEN_UP_LINE), hearing)
                .getMDCPropertyMap()).containsEntry(STEP, token));
        expired.forEach((hearing, token) -> assertThat(lineFor(lines(events, EXPIRED_LINE), hearing)
                .getMDCPropertyMap()).containsEntry(STEP, token));
    }

    // ---------------------------------------------------------------- the guards and locks of the store's writes

    /** The one unverified give-up whose period has not ended, as a run reads it. */
    private static GiveUpCheckRow liveCheck(final Rig rig) {
        final Instant now = client.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
        return rig.store().giveUpChecks(now, 1).getFirst();
    }

    /** Makes the write under a fresh lease of the rig; whether it was made. */
    private static boolean leased(final Rig rig, final FencedWrite write) {
        final RunLease lease = rig.lock().acquire().orElseThrow();
        try {
            return write.write(rig.store(), lease);
        } finally {
            client.sql("DELETE FROM bulk_job_lock").update();
        }
    }

    @Test
    @DisplayName("An expiry re-checks the verification period on the database clock: a give-up still inside it is left")
    void an_expiry_should_recheck_the_verification_period() {
        batch(BULK);
        final UUID hearing = givenUp(BULK, null, "interval '23 hours'", "interval '1 hour'");
        final Instant checkedAt = instant(hearing, CHECKED_AT);
        final Rig rig = rig();
        final GiveUpCheckRow read = liveCheck(rig);

        assertThat(leased(rig, (store, lease) -> store.expire(lease, read, new Recording())))
                .as("inside its period: lost").isFalse();

        assertGiveUpUnchanged(hearing, checkedAt);
        assertThat(EXPIRED).isEmpty();
    }

    @Test
    @DisplayName("FR-018a: a give-up re-checks the settle delay: a row past its budget but parked again lately is left")
    void a_give_up_should_recheck_the_settle_delay() {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, CONFLICT_PENDING, "SHARE_SENT", "interval '40 minutes'",
                "interval '30 seconds'");
        final Rig rig = rig();
        final UnconfirmedRow read = rig.store().unconfirmed().getFirst();

        assertThat(leased(rig, (store, lease) -> store.giveUp(lease, read, new RowDecision.GiveUp(
                ReconcileStatus.NOT_SHARED, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.UNVERIFIED),
                new Recording()))).as("within the settle delay: lost").isFalse();

        assertUnchanged(hearing, CONFLICT_PENDING);
        assertThat(GIVEN_UP).isEmpty();
    }

    @Test
    @DisplayName("A check, correction or expiry of a give-up verified since it was read, its version kept, is lost")
    void a_give_up_verified_since_it_was_read_should_be_left() {
        batch(BULK);
        final UUID hearing = givenUp(BULK, null, "interval '25 hours'", "interval '1 hour'");
        final Rig rig = rig();
        final GiveUpCheckRow read = rig.store().expiredGiveUps().getFirst();
        client.sql("UPDATE bulk_resulting_hearing SET give_up_check = 'VERIFIED' WHERE hearing_id = :h")
                .param("h", hearing).update();
        final Instant checkedAt = instant(hearing, CHECKED_AT);

        assertThat(leased(rig, (store, lease) -> store.recordCheck(lease, read,
                new RowDecision.CheckOutcome(null, null, null), new Recording()))).as("check").isFalse();
        assertThat(leased(rig, (store, lease) -> store.correct(lease, read,
                new RowDecision.CheckOutcome(GiveUpCheck.CORRECTED, SUBMITTER, DAY_START), new Recording())))
                .as("correction").isFalse();
        assertThat(leased(rig, (store, lease) -> store.expire(lease, read, new Recording()))).as("expiry").isFalse();

        final Map<String, Object> row = row(hearing);
        assertThat(row.get(STATUS)).isEqualTo(NOT_SHARED);
        assertThat(row.get(GIVE_UP_CHECK)).as("still verified").isEqualTo(VERIFIED);
        assertThat(row.get(ROW_VERSION)).isEqualTo(5);
        assertThat(instant(hearing, CHECKED_AT)).as("check time kept").isEqualTo(checkedAt);
        assertThat(CORRECTED).isEmpty();
        assertThat(EXPIRED).isEmpty();
    }

    private static void holdsSlot(final UUID hearing) {
        client.sql("""
                        UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() - interval '10 minutes'
                        WHERE token_id = 1""").param("b", BULK).param("h", hearing).update();
    }

    private static int slotsTaken() {
        return client.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                .single();
    }

    @Test
    @DisplayName("A give-up of a row that holds a slot frees it in the same change")
    void a_give_up_should_free_a_held_slot() {
        batch(BULK);
        final UUID hearing = overdue(BULK, null);
        holdsSlot(hearing);
        final Rig rig = rig();
        final UnconfirmedRow read = rig.store().unconfirmed().getFirst();

        assertThat(leased(rig, (store, lease) -> store.giveUp(lease, read, new RowDecision.GiveUp(
                ReconcileStatus.NOT_SHARED, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.VERIFIED),
                new Recording()))).as("given up").isTrue();

        assertGivenUp(hearing, VERIFIED, "SHARE_SENT");
        assertThat(slotsTaken()).as("its slot freed").isZero();
    }

    @Test
    @DisplayName("A correction of a row that holds a slot frees it in the same change")
    void a_correction_should_free_a_held_slot() {
        batch(BULK);
        final UUID hearing = givenUp(BULK, null, "interval '2 hours'", "interval '1 hour'");
        holdsSlot(hearing);
        final Rig rig = rig();
        final GiveUpCheckRow read = liveCheck(rig);

        assertThat(leased(rig, (store, lease) -> store.correct(lease, read,
                new RowDecision.CheckOutcome(GiveUpCheck.CORRECTED, SUBMITTER, DAY_START), new Recording())))
                .as("corrected").isTrue();

        assertThat(row(hearing).get(STATUS)).isEqualTo("SUCCESS");
        assertThat(slotsTaken()).as("its slot freed").isZero();
    }

    /**
     * Makes the write while another transaction, having taken the row, holds it for two seconds; the database
     * time just before it let the row go.
     */
    private static Instant heldByAnother(final Runnable takeRow, final BooleanSupplier write) throws Exception {
        final CountDownLatch held = new CountDownLatch(1);
        try (ExecutorService holder = Executors.newSingleThreadExecutor()) {
            final Future<Instant> released = holder.submit(() -> new TransactionTemplate(transactionManager)
                    .execute(status -> {
                        takeRow.run();
                        held.countDown();
                        client.sql("SELECT pg_sleep(2)").query().listOfRows();
                        return client.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
                    }));
            assertThat(held.await(10, TimeUnit.SECONDS)).as("the other writer holds the row").isTrue();
            assertThat(write.getAsBoolean()).as("written once the row was let go").isTrue();
            return released.get(10, TimeUnit.SECONDS);
        }
    }

    private static void takeRow(final UUID hearing) {
        client.sql("SELECT 1 FROM bulk_resulting_hearing WHERE hearing_id = :h FOR UPDATE").param("h", hearing)
                .query(Integer.class).single();
    }

    @Test
    @DisplayName("Timing: a give-up, check and correction that waited on the row write the time they got it")
    void writes_should_read_their_time_after_the_row_lock() throws Exception {
        batch(BULK);
        final Rig rig = rig();
        final UUID overdue = overdue(BULK, null);
        final UnconfirmedRow unconfirmed = rig.store().unconfirmed().getFirst();
        final Instant freeForGiveUp = heldByAnother(() -> takeRow(overdue), () -> leased(rig, (store, lease) ->
                store.giveUp(lease, unconfirmed, new RowDecision.GiveUp(ReconcileStatus.NOT_SHARED,
                        ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.VERIFIED), new Recording())));
        final UUID givenUp = givenUp(BULK, null, "interval '2 hours'", "interval '1 hour'");
        final GiveUpCheckRow unread = liveCheck(rig);
        final Instant freeForCheck = heldByAnother(() -> takeRow(givenUp), () -> leased(rig, (store, lease) ->
                store.recordCheck(lease, unread, new RowDecision.CheckOutcome(null, null, null), new Recording())));
        final Instant checkedAt = instant(givenUp, CHECKED_AT);
        final GiveUpCheckRow checked = liveCheck(rig);
        final Instant freeForCorrection = heldByAnother(() -> takeRow(givenUp), () -> leased(rig, (store, lease) ->
                store.correct(lease, checked, new RowDecision.CheckOutcome(GiveUpCheck.CORRECTED, SUBMITTER, DAY_START),
                        new Recording())));

        assertThat(List.of(instant(overdue, GIVEN_UP_AT).isBefore(freeForGiveUp), checkedAt.isBefore(freeForCheck),
                instant(givenUp, CHECKED_AT).isBefore(freeForCorrection)))
                .as("give-up, check, correction: written with a time before the row was let go")
                .containsExactly(false, false, false);
    }

    @Test
    @DisplayName("Timing: an expiry that waited on the row decides on the time it got it, when the period had ended")
    void an_expiry_should_read_its_time_after_the_row_lock() throws Exception {
        batch(BULK);
        final Rig rig = rig();
        final UUID hearing = givenUp(BULK, null, "interval '23 hours'", "interval '1 hour'");
        final GiveUpCheckRow read = liveCheck(rig);

        heldByAnother(() -> client.sql("""
                        UPDATE bulk_resulting_hearing
                           SET given_up_at = clock_timestamp() - interval '24 hours' + interval '1 second'
                         WHERE hearing_id = :h""").param("h", hearing).update(),
                () -> leased(rig, (store, lease) -> store.expire(lease, read, new Recording())));

        assertThat(row(hearing).get(GIVE_UP_CHECK)).isEqualTo("EXPIRED");
    }

    /** The saturated rig, and the give-ups it starts with. */
    private record Saturated(Rig rig, List<UUID> giveUps) {
    }

    /**
     * Seeds the given number of give-ups, given up a second apart and not read since, their reads answered as
     * given, and ten overdue UNCONFIRMED rows read not shared, under the saturated settings; each read moves
     * the run's clock on 14.8 s, so a run makes six reads (the cutoff 90 s on, a read admitted while 2 s are
     * left).
     */
    private static Saturated saturate(final int giveUps, final Consumer<UUID> answer) {
        batch(BULK);
        final List<UUID> seeded = new ArrayList<>();
        for (int index = 0; index < giveUps; index++) {
            final String age = "interval '%d seconds'".formatted(100 - index);
            final UUID hearing = givenUp(BULK, null, age, age);
            answer.accept(hearing);
            seeded.add(hearing);
        }
        for (int index = 0; index < 10; index++) {
            final String age = "interval '%d minutes'".formatted(50 - index);
            share(unconfirmed(BULK, null, "SHARE_SENT", age, age), resultLines());
        }
        ADVANCE_PER_READ.set(Duration.ofMillis(14_800).toNanos());
        return new Saturated(rig(SATURATED), List.copyOf(seeded));
    }
}

package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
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
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.Rollup;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileDecider;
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
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * 006 User Story 2: UNCONFIRMED rows settled from hearing's own record (FR-011 to FR-015; data-model.md,
 * Settling; quickstart.md, the rows with {@code age=5}). Each run is the real runner, called directly with a
 * lease from {@link JdbcRunLock}, over the real store, fence, decider and reader; hearing's share result
 * is stubbed in WireMock for the submitter stored on the batch only. Rows read two target offences and
 * the batch template has one line, except where a case gives it two. No Spring context: one schema migrated
 * by Flyway from V1. Every fixture is synthetic.
 */
@Testcontainers
@DisplayName("Settling UNCONFIRMED rows from hearing's record (US2; FR-011 to FR-015)")
class ReconcileSettleIT {

    private static final String SCHEMA = "reconcile_settle";
    private static final Duration EVENT_WAIT = Duration.ofSeconds(60);
    private static final Duration BUDGET = Duration.ofMinutes(30);
    private static final ReconcileSettings SETTINGS = new ReconcileSettings(Duration.ofMinutes(5), BUDGET,
            Duration.ofSeconds(255), Duration.ofSeconds(30), Duration.ofSeconds(30), Duration.ofSeconds(2),
            Duration.ofSeconds(10), 10, 10, 50, Duration.ofHours(24), EVENT_WAIT);
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777c01");
    private static final UUID OTHER_SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777c02");
    private static final UUID CLERK = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-000000000c01");
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111c01");
    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000c01");
    private static final UUID BULK_2 = UUID.fromString("b0000000-0000-4000-8000-000000000c02");
    private static final UUID BULK_3 = UUID.fromString("b0000000-0000-4000-8000-000000000c03");
    private static final UUID BULK_4 = UUID.fromString("b0000000-0000-4000-8000-000000000c04");
    private static final UUID CASE = UUID.fromString("ca000000-0000-4000-8000-000000000c01");
    private static final UUID DEFENDANT = UUID.fromString("d0000000-0000-4000-8000-000000000c01");
    private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000c01");
    private static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000c02");
    private static final String DAY = "2026-12-01";
    private static final Instant DAY_START = Instant.parse("2026-12-01T00:00:00Z");
    private static final String TARGETS = """
            [{"caseId": "%s", "defendants": [{"defendantId": "%s", "offenceIds": ["%s", "%s"]}]}]"""
            .formatted(CASE, DEFENDANT, O1, O2);
    private static final String SHARE_TYPE = "application/vnd.hearing.get-share-result-v2+json";
    private static final String PARK_DETAIL = "synthetic park detail";
    private static final String CONFLICT_PENDING = "CONFLICT_PENDING";
    private static final String ALL_TARGETS_SHARED_PENDING = "ALL_TARGETS_SHARED_PENDING";
    private static final String STILL_UNCONFIRMED = "UNCONFIRMED";
    private static final String SETTLED = "interval '5 minutes'";
    private static final String JUST_NOW = "interval '0 seconds'";
    private static final String STATUS = "status";
    private static final String FAILURE_CODE = "failure_code";
    private static final String FAILURE_DETAIL = "failure_detail";
    private static final String SHARED_BY = "shared_by";
    private static final String SHARED_AT = "shared_at";
    private static final String ROW_VERSION = "row_version";
    private static final String UPDATED = "updated_recently";
    private static final String DONE = "done_count";
    private static final String FAILED = "failed_count";
    /** A settle as SUCCESS by the submitter on the day, written through the store directly. */
    private static final RowDecision SHARED = new RowDecision.Settle(ReconcileStatus.SUCCESS, SUBMITTER, DAY_START);

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());
    private static final AtomicReference<Runnable> BETWEEN_READ_AND_WRITE = new AtomicReference<>();
    private static final AtomicReference<RunCounts> FINISHED = new AtomicReference<>();

    private static JdbcClient client;
    private static JdbcRunLock lock;
    private static DataSourceTransactionManager transactionManager;
    private static RunFence fence;
    private static JdbcReconcileStore store;
    private static ReconcileRunner runner;

    /** The reader with its test-only pause point: runs the suite's change once, between a read and its write. */
    private static final class PausingReader extends ReconcileHearingReader {

        private PausingReader(final String baseUrl) {
            super(baseUrl, SETTINGS.connectTimeout(), SETTINGS.readTimeout(), new NoOpCallObserver());
        }

        @Override
        protected void pauseAt(final PausePoint point) {
            final Runnable change = BETWEEN_READ_AND_WRITE.getAndSet(null);
            if (change != null) {
                change.run();
            }
        }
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
        fence = new RunFence(client, ReconcileConfiguration.fenceTransactions(transactionManager), System::nanoTime);
        store = storeTelling(new NoOpPipelineObserver());
        lock = new JdbcRunLock(client, SETTINGS.lockAtMostFor(), SETTINGS.lockAtLeastFor(), SETTINGS.runMargin(),
                "settle-it", System::nanoTime);
        final ReconcileObserver observer = new ReconcileObserver() {
            @Override
            public void runFinished(final UUID runId, final RunOutcome outcome, final Instant start, final Instant end,
                                    final RunCounts counts) {
                FINISHED.set(counts);
            }
        };
        runner = new ReconcileRunner(store, new PausingReader(Loopback.baseUrl(WIREMOCK)), new ReconcileDecider(),
                observer, SETTINGS, System::nanoTime);
    }

    @AfterAll
    static void stop() {
        WIREMOCK.stop();
    }

    @BeforeEach
    void empty() {
        WIREMOCK.resetAll();
        BETWEEN_READ_AND_WRITE.set(null);
        FINISHED.set(null);
        client.sql("DELETE FROM bulk_job_lock").update();
        client.sql("UPDATE bulk_resulting_hearing SET inflight_slot = NULL").update();
        client.sql("UPDATE bulk_inflight SET hearing_id = NULL, bulk_id = NULL, taken_at = NULL").update();
        for (final String table : List.of("bulk_draft_owner", "bulk_resulting_hearing", "bulk_resulting")) {
            client.sql("DELETE FROM " + table).update();
        }
    }

    // ---------------------------------------------------------------- seeding

    private static void batch(final UUID bulkId, final UUID submitter) {
        batch(bulkId, submitter, "[{}]");
    }

    /** A batch on the day with the template given (a JSON array, one element a template line). */
    private static void batch(final UUID bulkId, final UUID submitter, final String template) {
        batch(bulkId, submitter, template, DAY);
    }

    /** A batch on the hearing day given, with the template given. */
    private static void batch(final UUID bulkId, final UUID submitter, final String template, final String day) {
        client.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode)
                        VALUES (:b, :u, 'hash', :c, CAST(:d AS date), CAST(:d AS date), CAST(:t AS jsonb),
                                'NOT_PRESENT', CAST('{"firstName": "Synthetic"}' AS jsonb), 'IN_PROGRESS', 1,
                                'enforce')""")
                .param("b", bulkId).param("u", submitter).param("c", COURT).param("d", day).param("t", template)
                .update();
    }

    private static void batch(final UUID bulkId) {
        batch(bulkId, SUBMITTER);
    }

    /**
     * An UNCONFIRMED row at SHARE_SENT reading two offences, its park (or none), first and last UNCONFIRMED
     * the given interval ago, last updated ten minutes ago, at row version 3.
     */
    private static UUID unconfirmed(final UUID bulkId, final String park, final String age) {
        final UUID hearing = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, failure_code, failure_detail,
                                                            first_unconfirmed_at, last_unconfirmed_at, updated_at,
                                                            row_version)
                        VALUES (:b, :h, 'UNCONFIRMED', 'SHARE_SENT', 1, 3, CAST(:targets AS jsonb),
                                CAST(:park AS text), CAST(:detail AS text), now() - %1$s, now() - %1$s,
                                now() - interval '10 minutes', 3)""".formatted(age))
                .param("b", bulkId).param("h", hearing).param("targets", TARGETS).param("park", park)
                .param("detail", park == null ? null : PARK_DETAIL).update();
        return hearing;
    }

    private static UUID finalRow(final UUID bulkId, final String status) {
        final UUID hearing = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, updated_at, row_version)
                        VALUES (:b, :h, :s, 'SHARE_SENT', 1, 3, CAST(:targets AS jsonb), now() - interval '10 minutes',
                                5)""")
                .param("b", bulkId).param("h", hearing).param("s", status).param("targets", TARGETS).update();
        return hearing;
    }

    /** This batch's line for the offence (template line 0), shared on the day. */
    private static String ours(final UUID bulkId, final UUID hearing, final UUID offence) {
        return ours(bulkId, hearing, offence, 0);
    }

    /** This batch's line for the offence and the template line given, shared on the day. */
    private static String ours(final UUID bulkId, final UUID hearing, final UUID offence, final int templateLine) {
        return """
                {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "%s"}"""
                .formatted(ResultLineIds.lineId(bulkId, hearing, offence, templateLine), offence, DAY);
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
        return sharePath(hearing, DAY);
    }

    private static String sharePath(final UUID hearing, final String day) {
        return "/hearing-query-api/query/api/rest/hearing/hearings/" + hearing + "/" + day + "/share-results";
    }

    /** Hearing's share result for the hearing, answered only to the submitter given. */
    private static void share(final UUID hearing, final UUID submitter, final int status, final String body) {
        share(hearing, DAY, submitter, status, body);
    }

    /** Hearing's share result for the hearing on the day given, answered only to the submitter given. */
    private static void share(final UUID hearing, final String day, final UUID submitter, final int status,
                              final String body) {
        WIREMOCK.stubFor(get(urlPathEqualTo(sharePath(hearing, day)))
                .withHeader("Accept", equalTo(SHARE_TYPE))
                .withHeader("CJSCPPUID", equalTo(submitter.toString()))
                .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json")
                        .withBody(body)));
    }

    private static void share(final UUID hearing, final String body) {
        share(hearing, SUBMITTER, 200, body);
    }

    /** A store over the suite's schema and fence that tells the given 004 hook of each roll-up. */
    private static JdbcReconcileStore storeTelling(final PipelineObserver pipelineObserver) {
        return new JdbcReconcileStore(client, new TransactionTemplate(transactionManager), BUDGET, EVENT_WAIT,
                SETTINGS.verificationPeriod(), Duration.ofSeconds(30), Duration.ofSeconds(5), fence, pipelineObserver,
                10);
    }

    // ---------------------------------------------------------------- running and reading

    /** One run under a fresh lease, completed, sending no command; its counts. */
    private static RunCounts run() {
        final RunLease lease = lock.acquire().orElseThrow();
        try {
            assertThat(runner.run(lease)).as("the run completes").isEqualTo(RunOutcome.COMPLETED);
        } finally {
            lock.release(lease);
            client.sql("DELETE FROM bulk_job_lock").update();
        }
        assertThat(WIREMOCK.findAll(postRequestedFor(anyUrl()))).as("no POST reached any stub").isEmpty();
        return FINISHED.get();
    }

    private static Map<String, Object> row(final UUID hearing) {
        return client.sql("""
                        SELECT status, failure_code, failure_detail, shared_by, shared_at, row_version,
                               updated_at > now() - interval '1 minute' AS updated_recently, inflight_slot
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    private static Instant sharedAt(final UUID hearing) {
        return client.sql("SELECT shared_at FROM bulk_resulting_hearing WHERE hearing_id = :h")
                .param("h", hearing).query(OffsetDateTime.class).single().toInstant();
    }

    private static Map<String, Object> batchRow(final UUID bulkId) {
        return client.sql("SELECT status, done_count, failed_count FROM bulk_resulting WHERE bulk_id = :b")
                .param("b", bulkId).query().singleRow();
    }

    /** Asserts the row is as seeded: UNCONFIRMED, its park kept, version 3, not updated. */
    private static void assertUnchanged(final UUID hearing, final String park) {
        final Map<String, Object> row = row(hearing);
        assertThat(row.get(STATUS)).as("still UNCONFIRMED").isEqualTo(STILL_UNCONFIRMED);
        assertThat(row.get(FAILURE_CODE)).as("park kept").isEqualTo(park);
        assertThat(row.get(ROW_VERSION)).as("row version kept").isEqualTo(3);
        assertThat(row.get(UPDATED)).as("updated_at kept").isEqualTo(false);
    }

    /** Asserts a settled row: the status, code and sharer, a new version and updated_at now, no slot. */
    private static void assertSettled(final UUID hearing, final String status, final String failureCode,
                                      final UUID sharedBy) {
        final Map<String, Object> row = row(hearing);
        assertThat(row.get(STATUS)).as("status").isEqualTo(status);
        assertThat(row.get(FAILURE_CODE)).as("failure code").isEqualTo(failureCode);
        assertThat(row.get(SHARED_BY)).as("shared by").isEqualTo(sharedBy);
        assertThat(row.get(ROW_VERSION)).as("row version + 1").isEqualTo(4);
        assertThat(row.get(UPDATED)).as("updated_at = now()").isEqualTo(true);
        assertThat(row.get("inflight_slot")).as("no slot").isNull();
    }

    private static int slotsTaken() {
        return client.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                .single();
    }

    // ---------------------------------------------------------------- scenarios

    @Test
    @DisplayName("US2 sc 1: shared on both offences with one of this batch's lines: SUCCESS, the submitter, the start "
            + "of the day; before the settle delay too; batch COMPLETED")
    void shared_with_this_batchs_line_should_settle_success() {
        batch(BULK);
        final UUID settled = unconfirmed(BULK, null, SETTLED);
        final UUID recent = unconfirmed(BULK, null, JUST_NOW);
        share(settled, resultLines(ours(BULK, settled, O1), clerks(O2)));
        share(recent, resultLines(ours(BULK, recent, O1), ours(BULK, recent, O2)));

        final RunCounts counts = run();

        for (final UUID hearing : List.of(settled, recent)) {
            assertSettled(hearing, "SUCCESS", null, SUBMITTER);
            assertThat(sharedAt(hearing)).as("the start of the day, Europe/London").isEqualTo(DAY_START);
            assertThat(row(hearing).get(FAILURE_DETAIL)).as("no failure detail").isNull();
        }
        assertThat(batchRow(BULK)).containsEntry(STATUS, "COMPLETED").containsEntry(DONE, 2).containsEntry(FAILED, 0);
        assertThat(slotsTaken()).as("no slot held").isZero();
        assertThat(counts.settledByStatus()).containsExactly(Map.entry("SUCCESS", 2));
        assertThat(counts.carriedForward()).isZero();
    }

    @Test
    @DisplayName("US2 sc 1: a two-line template: this batch's line for its second template line is its own, so the "
            + "day settles SUCCESS")
    void a_line_for_the_second_template_line_should_settle_success() {
        batch(BULK, SUBMITTER, "[{}, {}]");
        final UUID hearing = unconfirmed(BULK, null, SETTLED);
        share(hearing, resultLines(clerks(O1), ours(BULK, hearing, O2, 1)));

        final RunCounts counts = run();

        assertSettled(hearing, "SUCCESS", null, SUBMITTER);
        assertThat(sharedAt(hearing)).isEqualTo(DAY_START);
        assertThat(counts.settledByStatus()).containsExactly(Map.entry("SUCCESS", 1));
    }

    @Test
    @DisplayName("US2 sc 1: a summer hearing day (British Summer Time): read on that day, and shared_at stored as the "
            + "start of the day in Europe/London, 23:00 UTC the day before")
    void a_summer_day_should_be_stored_as_the_start_of_the_london_day() {
        final String summer = "2026-07-15";
        batch(BULK, SUBMITTER, "[{}]", summer);
        final UUID hearing = unconfirmed(BULK, null, SETTLED);
        share(hearing, summer, SUBMITTER, 200, resultLines(
                """
                {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "%s"}"""
                        .formatted(ResultLineIds.lineId(BULK, hearing, O1, 0), O1, summer),
                """
                {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "%s"}"""
                        .formatted(ResultLineIds.lineId(BULK, hearing, O2, 0), O2, summer)));

        final RunCounts counts = run();

        assertSettled(hearing, "SUCCESS", null, SUBMITTER);
        assertThat(sharedAt(hearing)).as("midnight in London in summer").isEqualTo(Instant.parse("2026-07-14T23:00:00Z"));
        assertThat(counts.settledByStatus()).containsExactly(Map.entry("SUCCESS", 1));
    }

    @Test
    @DisplayName("US2 sc 2: shared on both offences, none of the lines this batch's: SHARED_ELSEWHERE, the sharer "
            + "and the day")
    void shared_by_another_should_settle_shared_elsewhere() {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, null, SETTLED);
        share(hearing, resultLines(clerks(O1), clerks(O2)));

        final RunCounts counts = run();

        assertSettled(hearing, "SHARED_ELSEWHERE", null, CLERK);
        assertThat(sharedAt(hearing)).isEqualTo(DAY_START);
        assertThat(batchRow(BULK)).containsEntry(STATUS, "COMPLETED").containsEntry(DONE, 1);
        assertThat(counts.settledByStatus()).containsExactly(Map.entry("SHARED_ELSEWHERE", 1));
    }

    @Test
    @DisplayName("US2 sc 3: CONFLICT_PENDING, the day partly or not shared: CONFLICT after the settle delay, its "
            + "detail kept; unchanged before it")
    void conflict_pending_should_settle_conflict_after_the_delay() {
        batch(BULK);
        final UUID partly = unconfirmed(BULK, CONFLICT_PENDING, SETTLED);
        final UUID none = unconfirmed(BULK, CONFLICT_PENDING, SETTLED);
        final UUID early = unconfirmed(BULK, CONFLICT_PENDING, JUST_NOW);
        share(partly, resultLines(ours(BULK, partly, O1)));
        share(none, resultLines());
        share(early, resultLines(ours(BULK, early, O1)));

        final RunCounts counts = run();

        for (final UUID hearing : List.of(partly, none)) {
            assertSettled(hearing, "CONFLICT", null, null);
            assertThat(row(hearing).get(FAILURE_DETAIL)).as("005's detail kept").isEqualTo(PARK_DETAIL);
            assertThat(row(hearing).get(SHARED_AT)).isNull();
        }
        assertUnchanged(early, CONFLICT_PENDING);
        assertThat(batchRow(BULK)).as("one row still open").containsEntry(STATUS, "IN_PROGRESS")
                .containsEntry(FAILED, 2);
        assertThat(counts.settledByStatus()).containsExactly(Map.entry("CONFLICT", 2));
    }

    @Test
    @DisplayName("US2 sc 4: ALL_TARGETS_SHARED_PENDING waits out a partly or not shared day and a refused read; "
            + "settled once both offences show shared")
    void all_targets_shared_pending_should_wait_until_shown_shared() {
        batch(BULK);
        final UUID partly = unconfirmed(BULK, ALL_TARGETS_SHARED_PENDING, SETTLED);
        final UUID none = unconfirmed(BULK, ALL_TARGETS_SHARED_PENDING, SETTLED);
        final UUID refused = unconfirmed(BULK, ALL_TARGETS_SHARED_PENDING, SETTLED);
        final UUID shared = unconfirmed(BULK, ALL_TARGETS_SHARED_PENDING, JUST_NOW);
        share(partly, resultLines(ours(BULK, partly, O1)));
        share(none, resultLines());
        share(refused, SUBMITTER, 403, "{}");
        share(shared, resultLines(ours(BULK, shared, O1), ours(BULK, shared, O2)));

        final RunCounts counts = run();

        assertUnchanged(partly, ALL_TARGETS_SHARED_PENDING);
        assertUnchanged(none, ALL_TARGETS_SHARED_PENDING);
        assertUnchanged(refused, ALL_TARGETS_SHARED_PENDING);
        assertSettled(shared, "SUCCESS", null, SUBMITTER);
        assertThat(counts.settledByStatus()).containsExactly(Map.entry("SUCCESS", 1));
        assertThat(counts.readsFailed()).as("FR-012: a refused read on this park is a failed read").isEqualTo(1);
        assertThat(counts.readsRefused()).isZero();
    }

    @Test
    @DisplayName("US2 sc 5: settling a batch's last waiting row rolls it up COMPLETED, PARTIAL or FAILED")
    void settling_the_last_row_should_roll_the_batch_up() {
        batch(BULK);
        batch(BULK_2);
        batch(BULK_3);
        batch(BULK_4);
        final UUID partialShared = unconfirmed(BULK, null, SETTLED);
        final UUID partialConflict = unconfirmed(BULK, CONFLICT_PENDING, SETTLED);
        final UUID failedRefused = unconfirmed(BULK_2, null, SETTLED);
        final UUID failedConflict = unconfirmed(BULK_2, CONFLICT_PENDING, SETTLED);
        finalRow(BULK_3, "SUCCESS");
        final UUID completedShared = unconfirmed(BULK_3, null, SETTLED);
        final UUID waiting = unconfirmed(BULK_4, null, SETTLED);
        share(partialShared, resultLines(ours(BULK, partialShared, O1), ours(BULK, partialShared, O2)));
        share(partialConflict, resultLines());
        share(failedRefused, SUBMITTER, 401, "{}");
        share(failedConflict, resultLines(ours(BULK_2, failedConflict, O2)));
        share(completedShared, resultLines(clerks(O1), clerks(O2)));
        share(waiting, resultLines(ours(BULK_4, waiting, O1)));

        run();

        assertThat(batchRow(BULK)).containsEntry(STATUS, "PARTIAL").containsEntry(DONE, 1).containsEntry(FAILED, 1);
        assertThat(batchRow(BULK_2)).containsEntry(STATUS, "FAILED").containsEntry(DONE, 0).containsEntry(FAILED, 2);
        assertThat(batchRow(BULK_3)).containsEntry(STATUS, "COMPLETED").containsEntry(DONE, 2)
                .containsEntry(FAILED, 0);
        assertThat(batchRow(BULK_4)).as("its row still waits").containsEntry(STATUS, "IN_PROGRESS");
        assertUnchanged(waiting, null);
    }

    @Test
    @DisplayName("US2 sc 6: a line whose sharedDate is not an ISO date makes the read a failed one: within its deadline "
            + "the row is unchanged, though the lines name this batch, and one failed read is counted")
    void a_malformed_shared_date_should_leave_the_row_unchanged_and_be_counted_as_a_failed_read() {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, null, SETTLED);
        share(hearing, resultLines(ours(BULK, hearing, O1),
                ours(BULK, hearing, O2).replace(DAY, DAY + "garbage")));

        final RunCounts counts = run();

        assertUnchanged(hearing, null);
        assertThat(counts.readsFailed()).isEqualTo(1);
        assertThat(counts.settledByStatus()).isEmpty();
        assertThat(batchRow(BULK)).containsEntry(STATUS, "IN_PROGRESS");
    }

    @Test
    @DisplayName("US2 sc 6: a failed or unreadable read leaves the row unchanged and is counted; a refused one makes "
            + "it NOT_ELIGIBLE (NOT_PERMITTED)")
    void failed_and_refused_reads_should_be_judged_as_fr_012_says() {
        batch(BULK);
        final UUID unavailable = unconfirmed(BULK, null, SETTLED);
        final UUID unreadable = unconfirmed(BULK, CONFLICT_PENDING, SETTLED);
        final UUID refused = unconfirmed(BULK, null, SETTLED);
        final UUID refusedConflict = unconfirmed(BULK, CONFLICT_PENDING, SETTLED);
        share(unavailable, SUBMITTER, 503, "{}");
        share(unreadable, SUBMITTER, 200, "{\"resultLines\": \"not a list\"}");
        share(refused, SUBMITTER, 403, "{}");
        share(refusedConflict, SUBMITTER, 401, "{}");

        final RunCounts counts = run();

        assertUnchanged(unavailable, null);
        assertUnchanged(unreadable, CONFLICT_PENDING);
        assertSettled(refused, "NOT_ELIGIBLE", "NOT_PERMITTED", null);
        assertSettled(refusedConflict, "NOT_ELIGIBLE", "NOT_PERMITTED", null);
        // Neither the spec nor data-model.md says; today's behaviour, kept and pinned: 005's detail stays.
        assertThat(row(refusedConflict).get(FAILURE_DETAIL)).as("005's detail kept from the CONFLICT_PENDING park")
                .isEqualTo(PARK_DETAIL);
        assertThat(row(refused).get(FAILURE_DETAIL)).as("no detail on a row not parked").isNull();
        assertThat(counts.readsFailed()).isEqualTo(2);
        assertThat(counts.readsRefused()).isEqualTo(2);
        assertThat(counts.settledByStatus()).containsExactly(Map.entry("NOT_ELIGIBLE", 2));
    }

    @Test
    @DisplayName("US2 sc 6: every read is made as the submitter stored on the row's own batch")
    void every_read_should_carry_the_batchs_submitter() {
        batch(BULK, SUBMITTER);
        batch(BULK_2, OTHER_SUBMITTER);
        final UUID first = unconfirmed(BULK, null, SETTLED);
        final UUID second = unconfirmed(BULK_2, null, SETTLED);
        share(first, SUBMITTER, 200, resultLines(ours(BULK, first, O1), ours(BULK, first, O2)));
        share(second, OTHER_SUBMITTER, 200, resultLines(ours(BULK_2, second, O1), ours(BULK_2, second, O2)));

        run();

        assertSettled(first, "SUCCESS", null, SUBMITTER);
        assertSettled(second, "SUCCESS", null, OTHER_SUBMITTER);
        final List<ServeEvent> reads = WIREMOCK.getAllServeEvents();
        assertThat(reads).as("one read a row").hasSize(2);
        assertThat(reads.stream().map(read -> read.getRequest().getUrl() + " as "
                + read.getRequest().getHeader("CJSCPPUID")).toList())
                .containsExactlyInAnyOrder(sharePath(first) + " as " + SUBMITTER,
                        sharePath(second) + " as " + OTHER_SUBMITTER);
    }

    @Test
    @DisplayName("A row changed by another writer between read and write is left as that writer left it, and judged "
            + "again on the next run")
    void a_row_changed_between_read_and_write_should_be_left_and_judged_again() {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, CONFLICT_PENDING, SETTLED);
        share(hearing, resultLines());
        BETWEEN_READ_AND_WRITE.set(() -> client.sql("""
                        UPDATE bulk_resulting_hearing SET failure_detail = 'changed by another writer',
                               row_version = row_version + 1
                        WHERE hearing_id = :h""").param("h", hearing).update());

        final RunCounts first = run();

        final Map<String, Object> left = row(hearing);
        assertThat(left.get(STATUS)).isEqualTo(STILL_UNCONFIRMED);
        assertThat(left.get(FAILURE_DETAIL)).isEqualTo("changed by another writer");
        assertThat(left.get(ROW_VERSION)).as("as the other writer left it").isEqualTo(4);
        assertThat(first.settledByStatus()).isEmpty();
        assertThat(first.carriedForward()).as("the lost write carried forward").isEqualTo(1);

        final RunCounts second = run();

        assertThat(row(hearing).get(STATUS)).as("judged again").isEqualTo("CONFLICT");
        assertThat(row(hearing).get(ROW_VERSION)).isEqualTo(5);
        assertThat(second.settledByStatus()).containsExactly(Map.entry("CONFLICT", 1));
    }

    @Test
    @DisplayName("A CONFLICT write re-checks the settle delay on the database clock: a park made again since the "
            + "read wins")
    void a_conflict_write_should_recheck_the_settle_delay() {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, CONFLICT_PENDING, SETTLED);
        share(hearing, resultLines());
        BETWEEN_READ_AND_WRITE.set(() -> client.sql("""
                        UPDATE bulk_resulting_hearing SET last_unconfirmed_at = now() WHERE hearing_id = :h""")
                .param("h", hearing).update());

        final RunCounts counts = run();

        assertThat(row(hearing).get(STATUS)).isEqualTo(STILL_UNCONFIRMED);
        assertThat(row(hearing).get(ROW_VERSION)).isEqualTo(3);
        assertThat(counts.carriedForward()).isEqualTo(1);
    }

    @Test
    @DisplayName("A CONFLICT write re-checks the park: a row no longer parked CONFLICT_PENDING since the read, its "
            + "version kept, is left as it is")
    void a_conflict_write_should_recheck_the_park() {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, CONFLICT_PENDING, SETTLED);
        share(hearing, resultLines());
        BETWEEN_READ_AND_WRITE.set(() -> client.sql("""
                        UPDATE bulk_resulting_hearing SET failure_code = NULL WHERE hearing_id = :h""")
                .param("h", hearing).update());

        final RunCounts counts = run();

        assertUnchanged(hearing, null);
        assertThat(row(hearing).get(FAILURE_DETAIL)).as("detail as it was").isEqualTo(PARK_DETAIL);
        assertThat(counts.settledByStatus()).isEmpty();
        assertThat(counts.carriedForward()).as("the lost write carried forward").isEqualTo(1);
    }

    @Test
    @DisplayName("FR-014: a settled row that holds a slot has it freed in the same change")
    void a_settled_row_holding_a_slot_should_have_it_freed() {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, null, SETTLED);
        client.sql("""
                        UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() - interval '10 minutes'
                        WHERE token_id = 1""").param("b", BULK).param("h", hearing).update();

        // Called directly: in a whole run, the orphaned-slot pass, which comes first, could free the slot instead.
        assertThat(settleDirectly(store, hearing, SHARED, () -> {})).as("the settle applied").isTrue();

        assertSettled(hearing, "SUCCESS", null, SUBMITTER);
        assertThat(slotsTaken()).as("its slot freed").isZero();
        assertThat(batchRow(BULK)).containsEntry(STATUS, "COMPLETED").containsEntry(DONE, 1);
    }

    @Test
    @DisplayName("US2 sc 1: a parked row settled SUCCESS has its park and 005's detail cleared, from either park")
    void a_parked_row_settled_success_should_have_its_detail_cleared() {
        batch(BULK);
        final UUID conflict = unconfirmed(BULK, CONFLICT_PENDING, SETTLED);
        final UUID allTargets = unconfirmed(BULK, ALL_TARGETS_SHARED_PENDING, SETTLED);
        share(conflict, resultLines(ours(BULK, conflict, O1), ours(BULK, conflict, O2)));
        share(allTargets, resultLines(ours(BULK, allTargets, O1), ours(BULK, allTargets, O2)));

        run();

        for (final UUID hearing : List.of(conflict, allTargets)) {
            assertSettled(hearing, "SUCCESS", null, SUBMITTER);
            assertThat(row(hearing).get(FAILURE_DETAIL)).as("005's detail cleared").isNull();
        }
    }

    @Test
    @DisplayName("A NOT_ELIGIBLE write re-checks the park: a row parked ALL_TARGETS_SHARED_PENDING since the read "
            + "is left")
    void a_not_eligible_write_should_recheck_the_park() {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, null, SETTLED);
        share(hearing, SUBMITTER, 403, "{}");
        BETWEEN_READ_AND_WRITE.set(() -> client.sql("""
                        UPDATE bulk_resulting_hearing SET failure_code = 'ALL_TARGETS_SHARED_PENDING'
                        WHERE hearing_id = :h""").param("h", hearing).update());

        run();

        assertThat(row(hearing).get(STATUS)).isEqualTo(STILL_UNCONFIRMED);
        assertThat(row(hearing).get(FAILURE_CODE)).isEqualTo(ALL_TARGETS_SHARED_PENDING);
        assertThat(row(hearing).get(ROW_VERSION)).isEqualTo(3);
    }

    @Test
    @DisplayName("FR-015: a final row is never changed, whether final when the run starts or made final between "
            + "read and write")
    void a_final_row_should_never_be_changed() {
        batch(BULK);
        final UUID alreadyFinal = finalRow(BULK, "NOT_SHARED");
        final UUID madeFinal = unconfirmed(BULK, CONFLICT_PENDING, SETTLED);
        share(alreadyFinal, resultLines(ours(BULK, alreadyFinal, O1), ours(BULK, alreadyFinal, O2)));
        share(madeFinal, resultLines());
        BETWEEN_READ_AND_WRITE.set(() -> client.sql("""
                        UPDATE bulk_resulting_hearing SET status = 'SUCCESS', failure_code = NULL, failure_detail = NULL,
                               shared_by = :u, shared_at = now(), row_version = row_version + 1
                        WHERE hearing_id = :h""").param("u", SUBMITTER).param("h", madeFinal).update());

        run();

        assertThat(row(alreadyFinal)).containsEntry(STATUS, "NOT_SHARED").containsEntry(ROW_VERSION, 5)
                .containsEntry(UPDATED, false);
        assertThat(row(madeFinal)).containsEntry(STATUS, "SUCCESS").containsEntry(ROW_VERSION, 4)
                .containsEntry(SHARED_BY, SUBMITTER);
        assertThat(WIREMOCK.getAllServeEvents()).as("only the UNCONFIRMED row read").hasSize(1);
    }

    @Test
    @DisplayName("FR-015: the write re-checks the status itself, so a row made final with its version kept is not "
            + "changed")
    void a_row_made_final_with_its_version_kept_should_not_be_changed() {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, null, SETTLED);
        share(hearing, resultLines(clerks(O1), clerks(O2)));
        BETWEEN_READ_AND_WRITE.set(() -> client.sql("""
                        UPDATE bulk_resulting_hearing SET status = 'NOT_SHARED' WHERE hearing_id = :h""")
                .param("h", hearing).update());

        run();

        assertThat(row(hearing)).containsEntry(STATUS, "NOT_SHARED").containsEntry(ROW_VERSION, 3)
                .containsEntry(SHARED_BY, null);
    }

    @Test
    @DisplayName("US2 sc 2: shared elsewhere on lines that name no sharer: SHARED_ELSEWHERE, shared_by NULL, the day")
    void shared_elsewhere_with_no_sharer_should_write_shared_by_null() {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, null, SETTLED);
        share(hearing, resultLines(unnamed(O1), unnamed(O2)));

        final RunCounts counts = run();

        assertSettled(hearing, "SHARED_ELSEWHERE", null, null);
        assertThat(sharedAt(hearing)).as("shared_at still the day").isEqualTo(DAY_START);
        assertThat(counts.settledByStatus()).containsExactly(Map.entry("SHARED_ELSEWHERE", 1));
    }

    /** A line shared on the day for the offence, not this batch's, naming no sharer. */
    private static String unnamed(final UUID offence) {
        return """
                {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "%s"}"""
                .formatted(UUID.randomUUID(), offence, DAY);
    }

    // ---------------------------------------------------------------- the store's settle, called directly

    /** Calls the store's settle for the row under a fresh lease, after the given change to the lease or schema. */
    private static boolean settleDirectly(final JdbcReconcileStore target, final UUID hearing,
                                          final RowDecision decision, final Runnable beforeSettle) {
        final UnconfirmedRow read = target.unconfirmed().stream().filter(row -> row.hearingId().equals(hearing))
                .findFirst().orElseThrow();
        final RunLease lease = lock.acquire().orElseThrow();
        try {
            beforeSettle.run();
            return target.settle(lease, read, decision);
        } finally {
            client.sql("DELETE FROM bulk_job_lock").update();
        }
    }

    @Test
    @DisplayName("Settle with its lease taken over before the change: cut off (LEASE_LOST), nothing written")
    void settle_with_its_lease_lost_should_be_cut_off_and_write_nothing() {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, null, SETTLED);

        assertThatThrownBy(() -> settleDirectly(store, hearing, SHARED, () -> client.sql(
                        "UPDATE bulk_job_lock SET locked_by = 'another-instance'").update()))
                .isExactlyInstanceOf(RunCutOffException.class)
                .hasMessage("Reconcile change cut off: LEASE_LOST");

        assertUnchanged(hearing, null);
        assertThat(batchRow(BULK)).containsEntry(STATUS, "IN_PROGRESS").containsEntry(DONE, 0);
    }

    @Test
    @DisplayName("Settle whose change the database refuses: failed with that SQLSTATE, nothing written")
    void settle_refused_by_the_database_should_fail_with_its_sql_state_and_write_nothing() {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, null, SETTLED);
        client.sql("""
                CREATE FUNCTION refuse_hearing_update() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'synthetic refusal' USING ERRCODE = 'P0001';
                END $$""").update();
        client.sql("""
                CREATE TRIGGER refuse_hearing_update BEFORE UPDATE ON bulk_resulting_hearing
                FOR EACH ROW EXECUTE FUNCTION refuse_hearing_update()""").update();
        try {
            assertThatThrownBy(() -> settleDirectly(store, hearing, SHARED, () -> {}))
                    .isExactlyInstanceOf(RunFailedException.class)
                    .hasMessage("Reconcile change failed: sqlState=P0001");
        } finally {
            client.sql("DROP TRIGGER refuse_hearing_update ON bulk_resulting_hearing").update();
            client.sql("DROP FUNCTION refuse_hearing_update()").update();
        }

        assertUnchanged(hearing, null);
        assertThat(batchRow(BULK)).containsEntry(STATUS, "IN_PROGRESS").containsEntry(DONE, 0);
    }

    @Test
    @DisplayName("Timing: a settling write takes its row lock before it reads its decision time, so one that waited "
            + "on the row decides on the time it got it")
    void a_settling_write_should_read_its_time_after_the_row_lock() throws Exception {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, CONFLICT_PENDING, SETTLED);
        final CountDownLatch locked = new CountDownLatch(1);
        try (ExecutorService holder = Executors.newSingleThreadExecutor()) {
            // Another writer holds the row for 4 s, having parked it again so the settle delay ends 2 s in.
            final Future<?> held = holder.submit(() -> new TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> {
                        client.sql("""
                                        UPDATE bulk_resulting_hearing
                                        SET last_unconfirmed_at = clock_timestamp() - :wait * interval '1 millisecond'
                                                                  + interval '2 seconds'
                                        WHERE hearing_id = :h""")
                                .param("wait", EVENT_WAIT.toMillis()).param("h", hearing).update();
                        locked.countDown();
                        final long until = System.nanoTime() + Duration.ofSeconds(4).toNanos();
                        while (until - System.nanoTime() > 0) {
                            LockSupport.parkNanos(until - System.nanoTime());
                        }
                    }));

            final boolean written = settleDirectly(store, hearing, new RowDecision.Conflict(), () -> {
                try {
                    assertThat(locked.await(10, TimeUnit.SECONDS)).as("the other writer holds the row").isTrue();
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            });
            held.get(10, TimeUnit.SECONDS);

            assertThat(written).as("decided once the row lock was got, after the settle delay").isTrue();
            assertThat(row(hearing).get(STATUS)).isEqualTo("CONFLICT");
        }
    }

    @Test
    @DisplayName("A settle with no sharer and no shared time writes shared_by and shared_at NULL")
    void settle_with_no_sharer_or_time_should_write_both_null() {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, null, SETTLED);

        assertThat(settleDirectly(store, hearing,
                new RowDecision.Settle(ReconcileStatus.SHARED_ELSEWHERE, null, null), () -> {})).isTrue();

        assertSettled(hearing, "SHARED_ELSEWHERE", null, null);
        assertThat(row(hearing).get(SHARED_AT)).isNull();
    }

    @Test
    @DisplayName("A decision that settles nothing is refused before any change, nothing written")
    void a_decision_that_settles_nothing_should_be_refused_and_write_nothing() {
        batch(BULK);
        final UUID hearing = unconfirmed(BULK, null, SETTLED);

        assertThatThrownBy(() -> settleDirectly(store, hearing, new RowDecision.Unchanged(), () -> {}))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("Not a settling decision: Unchanged");
        assertThatThrownBy(() -> settleDirectly(store, hearing, new RowDecision.Resume(Step.ATTENDANCE_SENT), () -> {}))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("Not a settling decision: Resume");

        assertUnchanged(hearing, null);
    }

    @Test
    @DisplayName("US2 sc 5: each settle that changes a batch's roll-up tells 004's hook once, with the roll-ups "
            + "before and after; a lost settle tells it nothing")
    void a_settle_should_tell_004s_hook_of_the_roll_up() {
        batch(BULK);
        batch(BULK_2);
        final UUID last = unconfirmed(BULK, null, SETTLED);
        final UUID first = unconfirmed(BULK_2, null, SETTLED);
        final UUID waiting = unconfirmed(BULK_2, null, SETTLED);
        final List<String> told = new CopyOnWriteArrayList<>();
        final JdbcReconcileStore telling = storeTelling(new PipelineObserver() {
            @Override
            public void batchRolledUp(final BulkRef bulkRef, final Rollup previousRollup, final Rollup newRollup,
                                      final Map<String, Integer> countsByFinalStatus, final OffsetDateTime createdAt) {
                told.add(bulkRef.bulkId() + " " + previousRollup.status() + "/" + previousRollup.doneCount() + " -> "
                        + newRollup.status() + "/" + newRollup.doneCount() + " " + countsByFinalStatus);
            }
        });

        assertThat(settleDirectly(telling, last, SHARED, () -> {})).isTrue();
        assertThat(settleDirectly(telling, first, SHARED, () -> client.sql(
                "UPDATE bulk_resulting_hearing SET row_version = row_version + 1 WHERE hearing_id = :h")
                .param("h", first).update())).as("lost").isFalse();
        assertThat(settleDirectly(telling, waiting, SHARED, () -> {})).isTrue();

        assertThat(told).containsExactly(
                BULK + " IN_PROGRESS/0 -> COMPLETED/1 {SUCCESS=1}",
                BULK_2 + " IN_PROGRESS/0 -> IN_PROGRESS/1 {SUCCESS=1}");
    }
}

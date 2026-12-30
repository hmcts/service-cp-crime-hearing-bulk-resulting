package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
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
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.HearingReadKey;
import uk.gov.hmcts.cp.bulkresulting.reconcile.HearingRecordReader;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReadOutcome;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileDecider;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileSettings;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunCounts;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunOutcome;
import uk.gov.hmcts.cp.bulkresulting.scheduling.JdbcRunLock;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineInvariants;

/**
 * 006 SC-002: the threshold workload handled in one run at the starting values (plan.md, Reserved checks and
 * Settings). Ten orphaned slots (every slot, each held by a row already final), ten unverified give-ups to
 * check (read before, so the run reserves its least, ten) and a hundred UNCONFIRMED rows past their give-up
 * deadline, each answered by hearing after half a second. Every overdue row is past its budget, so it takes
 * its one share read and no draft read (FR-011); a resume candidate's second read is not part of the workload.
 * The run must complete inside its lease less the run margin (225 s), with nothing carried forward and at most
 * {@code readsInFlight} reads open at once. The 5 s figure of the non-functional test is not asserted here.
 * Real runner, store, fence, decider and reader over one schema migrated from V1; no Spring context. Every
 * fixture is synthetic.
 */
@Testcontainers
@DisplayName("The threshold workload handled in one run (SC-002)")
class ReconcileThresholdIT {

    private static final String SCHEMA = "reconcile_threshold";
    private static final Duration EVENT_WAIT = Duration.ofSeconds(60);
    private static final Duration BUDGET = Duration.ofMinutes(30);
    /** The starting values (spec FR-026; plan.md, Settings). */
    private static final ReconcileSettings SETTINGS = new ReconcileSettings(Duration.ofMinutes(5), BUDGET,
            Duration.ofSeconds(255), Duration.ofSeconds(30), Duration.ofSeconds(30), Duration.ofSeconds(2),
            Duration.ofSeconds(10), 10, 10, 50, Duration.ofHours(24), EVENT_WAIT);
    private static final int ORPHANS = 10;
    private static final int CHECKS = 10;
    private static final int OVERDUE_BATCHES = 10;
    private static final int OVERDUE_PER_BATCH = 10;
    private static final int OVERDUE = OVERDUE_BATCHES * OVERDUE_PER_BATCH;
    private static final int ANSWER_MILLIS = 500;
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777e01");
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111e01");
    private static final UUID ORPHAN_BATCH = UUID.fromString("b0000000-0000-4000-8000-000000000e01");
    private static final UUID CHECK_BATCH = UUID.fromString("b0000000-0000-4000-8000-000000000e02");
    private static final String DAY = "2026-12-01";
    private static final String TARGETS = """
            [{"caseId": "ca000000-0000-4000-8000-000000000e01", "defendants": [
                {"defendantId": "d0000000-0000-4000-8000-000000000e01",
                 "offenceIds": ["f0000000-0000-4000-8000-000000000e01", "f0000000-0000-4000-8000-000000000e02"]}]}]""";
    private static final String SHARE_TYPE = "application/vnd.hearing.get-share-result-v2+json";
    private static final String SHARE_PATHS =
            "/hearing-query-api/query/api/rest/hearing/hearings/[0-9a-f-]{36}/" + DAY + "/share-results";
    private static final String DRAFT_PATHS =
            "/hearing-query-api/query/api/rest/hearing/hearings/[0-9a-f-]{36}/" + DAY + "/draft-result";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());
    private static final AtomicReference<Finished> FINISHED = new AtomicReference<>();

    private static JdbcClient client;
    private static JdbcRunLock lock;
    private static ReconcileRunner runner;
    private static CountingReader reader;

    /** What the run told its hook at its end. */
    private record Finished(RunOutcome outcome, Instant start, Instant end, RunCounts counts) {
    }

    /** The real reader, counting the reads open at once and the most seen. */
    private static final class CountingReader implements HearingRecordReader {

        private final HearingRecordReader delegate;
        private final AtomicInteger open = new AtomicInteger();
        private final AtomicInteger most = new AtomicInteger();

        private CountingReader(final HearingRecordReader delegate) {
            this.delegate = delegate;
        }

        @Override
        public ReadOutcome readShare(final HearingReadKey key) {
            most.accumulateAndGet(open.incrementAndGet(), Math::max);
            try {
                return delegate.readShare(key);
            } finally {
                open.decrementAndGet();
            }
        }

        @Override
        public ReadOutcome readDraft(final HearingReadKey key) {
            most.accumulateAndGet(open.incrementAndGet(), Math::max);
            try {
                return delegate.readDraft(key);
            } finally {
                open.decrementAndGet();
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
        final DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        final RunFence fence = new RunFence(client, ReconcileConfiguration.fenceTransactions(transactionManager),
                System::nanoTime);
        final JdbcReconcileStore store = new JdbcReconcileStore(client, new TransactionTemplate(transactionManager),
                BUDGET, EVENT_WAIT, SETTINGS.verificationPeriod(), Duration.ofSeconds(30), Duration.ofSeconds(5),
                fence, new NoOpPipelineObserver(), 10);
        lock = new JdbcRunLock(client, SETTINGS.lockAtMostFor(), SETTINGS.lockAtLeastFor(), SETTINGS.runMargin(),
                "threshold-it", System::nanoTime);
        reader = new CountingReader(new ReconcileHearingReader(Loopback.baseUrl(WIREMOCK), SETTINGS.connectTimeout(),
                SETTINGS.readTimeout(), new NoOpCallObserver()));
        final ReconcileObserver observer = new ReconcileObserver() {
            @Override
            public void runFinished(final UUID runId, final RunOutcome outcome, final Instant start, final Instant end,
                                    final RunCounts counts) {
                FINISHED.set(new Finished(outcome, start, end, counts));
            }
        };
        runner = new ReconcileRunner(store, reader, new ReconcileDecider(), observer, SETTINGS, System::nanoTime);
    }

    @AfterAll
    static void stop() {
        WIREMOCK.stop();
    }

    // ---------------------------------------------------------------- seeding

    private static void batch(final UUID bulkId) {
        client.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode)
                        VALUES (:b, :u, 'hash', :c, CAST(:d AS date), CAST(:d AS date), CAST('[{}]' AS jsonb),
                                'NOT_PRESENT', CAST('{"firstName": "Synthetic"}' AS jsonb), 'IN_PROGRESS', 1,
                                'enforce')""")
                .param("b", bulkId).param("u", SUBMITTER).param("c", COURT).param("d", DAY).update();
    }

    /** A row already final (SUCCESS) whose slot a fault left held: an orphaned slot. */
    private static void orphan(final int slot) {
        final UUID hearing = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, updated_at, row_version)
                        VALUES (:b, :h, 'SUCCESS', 'SHARE_SENT', 1, 3, CAST(:t AS jsonb),
                                now() - interval '10 minutes', 5)""")
                .param("b", ORPHAN_BATCH).param("h", hearing).param("t", TARGETS).update();
        client.sql("""
                        UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() - interval '1 hour'
                        WHERE token_id = :slot""")
                .param("b", ORPHAN_BATCH).param("h", hearing).param("slot", slot).update();
    }

    /** An unverified NOT_SHARED give-up made two hours ago and read since, so it is not unread. */
    private static void givenUp() {
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, failure_code, given_up_at, give_up_check,
                                                            give_up_checked_at, updated_at, row_version)
                        VALUES (:b, :h, 'NOT_SHARED', 'SHARE_SENT', 1, 3, CAST(:t AS jsonb), 'OUTCOME_NOT_CONFIRMED',
                                now() - interval '2 hours', 'UNVERIFIED', now() - interval '30 minutes',
                                now() - interval '30 minutes', 5)""")
                .param("b", CHECK_BATCH).param("h", UUID.randomUUID()).param("t", TARGETS).update();
    }

    /** An UNCONFIRMED row at SHARE_SENT, not parked, first and last UNCONFIRMED 31 minutes ago: past D. */
    private static void overdueRow(final UUID bulkId) {
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, first_unconfirmed_at, last_unconfirmed_at,
                                                            updated_at, row_version)
                        VALUES (:b, :h, 'UNCONFIRMED', 'SHARE_SENT', 1, 3, CAST(:t AS jsonb),
                                now() - interval '31 minutes', now() - interval '31 minutes',
                                now() - interval '31 minutes', 3)""")
                .param("b", bulkId).param("h", UUID.randomUUID()).param("t", TARGETS).update();
    }

    private static int count(final String sql) {
        return client.sql(sql).query(Integer.class).single();
    }

    // ---------------------------------------------------------------- the run

    @Test
    @DisplayName("10 orphaned slots, 10 reserved checks and 100 overdue rows, answered after 0.5 s: one run, "
            + "completed inside the lease less the margin, nothing carried forward")
    void the_threshold_workload_should_be_handled_in_one_run() {
        batch(ORPHAN_BATCH);
        batch(CHECK_BATCH);
        for (int slot = 1; slot <= ORPHANS; slot++) {
            orphan(slot);
        }
        for (int check = 0; check < CHECKS; check++) {
            givenUp();
        }
        final List<UUID> overdueBatches = new ArrayList<>();
        for (int b = 0; b < OVERDUE_BATCHES; b++) {
            final UUID bulkId = UUID.randomUUID();
            overdueBatches.add(bulkId);
            batch(bulkId);
            for (int r = 0; r < OVERDUE_PER_BATCH; r++) {
                overdueRow(bulkId);
            }
        }
        WIREMOCK.stubFor(get(urlPathMatching(SHARE_PATHS))
                .withHeader("Accept", equalTo(SHARE_TYPE))
                .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withFixedDelay(ANSWER_MILLIS).withBody("{\"resultLines\": []}")));

        final RunLease lease = lock.acquire().orElseThrow();
        final RunOutcome outcome;
        try {
            outcome = runner.run(lease);
        } finally {
            lock.release(lease);
        }

        assertThat(outcome).as("the run completes").isEqualTo(RunOutcome.COMPLETED);
        final Finished finished = FINISHED.get();
        assertThat(finished.outcome()).as("the hook told the same outcome").isEqualTo(RunOutcome.COMPLETED);
        assertThat(Duration.between(finished.start(), finished.end()))
                .as("handled inside lock-at-most-for less the run margin")
                .isLessThan(SETTINGS.lockAtMostFor().minus(SETTINGS.runMargin()));
        assertThat(finished.end()).as("ended before the run's cutoff").isBefore(lease.cutoff());
        final RunCounts counts = finished.counts();
        assertThat(counts.slotsFreed()).as("every orphaned slot freed").isEqualTo(ORPHANS);
        assertThat(counts.checksMade()).as("every reserved check read").isEqualTo(CHECKS);
        assertThat(counts.verified()).as("every check verified (not shared)").isEqualTo(CHECKS);
        assertThat(counts.givenUpVerified()).as("every overdue row given up on its read").isEqualTo(OVERDUE);
        assertThat(counts.givenUpUnverified()).as("no unverified give-up").isZero();
        assertThat(counts.carriedForward()).as("nothing carried forward").isZero();
        assertThat(counts.readsFailed()).as("no read failed").isZero();
        assertThat(counts.readsRefused()).as("no read refused").isZero();
        assertThat(counts.expired()).as("no give-up expired").isZero();

        assertThat(WIREMOCK.findAll(getRequestedFor(urlPathMatching(SHARE_PATHS))))
                .as("one share read for each check and each overdue row").hasSize(CHECKS + OVERDUE)
                .allSatisfy(request -> assertThat(request.getHeader("CJSCPPUID")).isEqualTo(SUBMITTER.toString()));
        assertThat(WIREMOCK.findAll(getRequestedFor(urlPathMatching(DRAFT_PATHS))))
                .as("no draft read past the budget").isEmpty();
        assertThat(WIREMOCK.findAll(postRequestedFor(anyUrl()))).as("no command sent").isEmpty();
        assertThat(reader.most.get()).as("the reads ran readsInFlight at once, never more")
                .isEqualTo(SETTINGS.readsInFlight());

        assertThat(PipelineInvariants.held(client)).as("no slot held").isZero();
        PipelineInvariants.checkAtRest(client, 10);
        assertThat(count("""
                SELECT count(*) FROM bulk_resulting_hearing
                WHERE status = 'NOT_SHARED' AND failure_code = 'OUTCOME_NOT_CONFIRMED' AND give_up_check = 'VERIFIED'
                  AND given_up_at IS NOT NULL AND first_unconfirmed_at IS NOT NULL"""))
                .as("every overdue row given up NOT_SHARED, verified").isEqualTo(OVERDUE);
        assertThat(count("""
                SELECT count(*) FROM bulk_resulting_hearing
                WHERE status = 'NOT_SHARED' AND give_up_check = 'VERIFIED' AND first_unconfirmed_at IS NULL"""))
                .as("every check verified").isEqualTo(CHECKS);
        assertThat(count("SELECT count(*) FROM bulk_resulting_hearing WHERE status = 'UNCONFIRMED'"))
                .as("no row left UNCONFIRMED").isZero();
        for (final UUID bulkId : overdueBatches) {
            assertThat(client.sql("""
                            SELECT status || ':' || hearing_count || ':' || done_count || ':' || failed_count
                            FROM bulk_resulting WHERE bulk_id = :b""").param("b", bulkId).query(String.class).single())
                    .as("each overdue batch rolled up").isEqualTo("FAILED:10:0:10");
        }
    }
}

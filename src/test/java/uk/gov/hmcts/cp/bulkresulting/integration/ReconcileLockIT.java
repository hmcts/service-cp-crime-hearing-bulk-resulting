package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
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
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcDraftOwners;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcHearingRows;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.batch.OutcomeRollup;
import uk.gov.hmcts.cp.bulkresulting.batch.RunFence;
import uk.gov.hmcts.cp.bulkresulting.config.ReconcileConfiguration;
import uk.gov.hmcts.cp.bulkresulting.cp.ReconcileHearingReader;
import uk.gov.hmcts.cp.bulkresulting.events.Decision;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEventKey;
import uk.gov.hmcts.cp.bulkresulting.events.persistence.JdbcOutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpOutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileDecider;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileSettings;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunCounts;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunOutcome;
import uk.gov.hmcts.cp.bulkresulting.scheduling.JdbcRunLock;
import uk.gov.hmcts.cp.bulkresulting.scheduling.ReconcileScheduler;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineInvariants;

/**
 * 006 User Story 6: reconcile runs on one instance at a time on the database's clock, sends no command and loses
 * safely to a worker or an event that changes a row first (FR-005 to FR-010; SC-005). Three instances share one
 * PostgreSQL schema, migrated by Flyway from V1, with no Spring context: each has its own connections (named by
 * {@code ApplicationName}), {@link JdbcRunLock}, {@link RunFence}, store, reader, runner and
 * {@link ReconcileScheduler}, as three pods would. Hearing's share result is stubbed in WireMock; a refused read
 * makes a row NOT_ELIGIBLE, so each run has one change to make. Ordering between threads is by latches and the
 * test-only pause points of the fence ({@code RunFence.pauseAt}) and the reader
 * ({@code ReconcileHearingReader.pauseAt}); a wait for the cutoff polls the database clock. Cases covered at the
 * fence and lease alone are not repeated here: a successor's acquire waiting on a change that holds the lease row,
 * a deadlock retried near the cutoff and the lease judged on the database clock whatever the monotonic clock reads
 * ({@code RunFenceIT}, {@code JdbcRunLockIT}). Every fixture is synthetic.
 */
@Testcontainers
@DisplayName("Reconcile runs once at a time and never fights the pipeline (US6; FR-005 to FR-010; SC-005)")
class ReconcileLockIT {

    private static final String SCHEMA = "reconcile_lock";
    /** The starting values (FR-026), the lease 255 s. */
    private static final ReconcileSettings LONG = new ReconcileSettings(Duration.ofMinutes(5), Duration.ofMinutes(30),
            Duration.ofSeconds(255), Duration.ofSeconds(30), Duration.ofSeconds(30), Duration.ofSeconds(2),
            Duration.ofSeconds(10), 10, 10, 50, Duration.ofHours(24), Duration.ofSeconds(60));
    /** A 6 s lease with a 2 s margin: the cutoff 4 s after the lease is taken; reads of at most 1.5 s. */
    private static final ReconcileSettings SHORT = new ReconcileSettings(Duration.ofMinutes(5), Duration.ofMinutes(30),
            Duration.ofSeconds(6), Duration.ofMillis(1), Duration.ofSeconds(2), Duration.ofMillis(500),
            Duration.ofSeconds(1), 10, 10, 50, Duration.ofHours(24), Duration.ofSeconds(60));
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777e01");
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111e01");
    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000e01");
    private static final UUID DEFENDANT = UUID.fromString("d0000000-0000-4000-8000-000000000e01");
    private static final String DAY = "2026-12-01";
    private static final String TARGETS = """
            [{"caseId": "ca000000-0000-4000-8000-000000000e01",
              "defendants": [{"defendantId": "%s", "offenceIds": ["f0000000-0000-4000-8000-000000000e01"]}]}]"""
            .formatted(DEFENDANT);
    private static final String SHARE_RESULTS = ".*/share-results";
    private static final String SUCCESS_EVENT = "public.events.hearing.hearing-resulted-success";
    private static final String STATUS = "status";
    private static final String ROW_VERSION = "row_version";
    private static final String NOT_ELIGIBLE = "NOT_ELIGIBLE";
    private static final String STILL_UNCONFIRMED = "UNCONFIRMED";
    private static final Duration PATIENCE = Duration.ofSeconds(30);
    /**
     * Ten minutes added to every reading of the monotonic clock: an offset that cancels out, since the run only
     * ever subtracts two readings of it (FR-010).
     */
    private static final long TEN_MINUTES = TimeUnit.MINUTES.toNanos(10);

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());

    private static String url;
    private static DataSource dataSource;
    private static JdbcClient client;
    private static DataSourceTransactionManager transactionManager;

    @BeforeAll
    static void start() {
        WIREMOCK.start();
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(SCHEMA).locations("classpath:db/migration").load().migrate();
        url = POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA;
        dataSource = new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
        client = JdbcClient.create(dataSource);
        transactionManager = new DataSourceTransactionManager(dataSource);
    }

    @AfterAll
    static void stop() {
        WIREMOCK.stop();
    }

    @BeforeEach
    void empty() {
        WIREMOCK.resetAll();
        WIREMOCK.stubFor(get(urlPathMatching(SHARE_RESULTS)).willReturn(aResponse().withStatus(403)));
        client.sql("DELETE FROM bulk_job_lock").update();
        client.sql("DELETE FROM bulk_event_inbox").update();
        client.sql("UPDATE bulk_resulting_hearing SET inflight_slot = NULL").update();
        client.sql("UPDATE bulk_inflight SET hearing_id = NULL, bulk_id = NULL, taken_at = NULL").update();
        for (final String table : List.of("bulk_draft_owner", "bulk_resulting_hearing", "bulk_resulting")) {
            client.sql("DELETE FROM " + table).update();
        }
        client.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode)
                        VALUES (:b, :u, 'hash', :c, CAST(:d AS date), CAST(:d AS date), CAST('[{}]' AS jsonb),
                                'NOT_PRESENT', CAST('{"firstName": "Synthetic"}' AS jsonb), 'IN_PROGRESS', 1,
                                'enforce')""")
                .param("b", BULK).param("u", SUBMITTER).param("c", COURT).param("d", DAY).update();
    }

    @AfterEach
    void noCommandAndInvariants() {
        assertThat(WIREMOCK.findAll(postRequestedFor(anyUrl()))).as("no command sent to any stub (US6 sc 4; FR-008)")
                .isEmpty();
        PipelineInvariants.check(client, 10);
    }

    // ---------------------------------------------------------------- instances

    /** What one run told its instance's hook. */
    private record Finished(RunOutcome outcome, Instant start, RunCounts counts) {
    }

    /** One pod: its own connections, lock, fence, store, reader, runner and scheduler. */
    private static final class Instance {

        private final JdbcClient jdbc;
        private final JdbcRunLock lock;
        private final ReconcileRunner runner;
        private final ReconcileScheduler scheduler;
        private final List<Finished> finished = new CopyOnWriteArrayList<>();
        private final AtomicReference<Runnable> afterRead = new AtomicReference<>();
        private final AtomicReference<Runnable> beforeCommit = new AtomicReference<>();

        private Instance(final String name, final ReconcileSettings settings, final LongSupplier nanoTime) {
            final DataSource own = new DriverManagerDataSource(url + "&ApplicationName=" + name,
                    POSTGRES.getUsername(), POSTGRES.getPassword());
            jdbc = JdbcClient.create(own);
            final DataSourceTransactionManager manager = new DataSourceTransactionManager(own);
            final RunFence fence = new RunFence(jdbc, ReconcileConfiguration.fenceTransactions(manager), nanoTime) {
                @Override
                protected void pauseAt(final PausePoint point) {
                    pause(beforeCommit);
                }
            };
            final JdbcReconcileStore store = new JdbcReconcileStore(jdbc, new TransactionTemplate(manager),
                    settings.giveUpBudget(), settings.eventWait(), settings.verificationPeriod(), Duration.ofSeconds(5),
                    Duration.ofSeconds(5), fence, new NoOpPipelineObserver(), 10);
            final ReconcileHearingReader reader = new ReconcileHearingReader(Loopback.baseUrl(WIREMOCK),
                    settings.connectTimeout(), settings.readTimeout(), new NoOpCallObserver()) {
                @Override
                protected void pauseAt(final PausePoint point) {
                    pause(afterRead);
                }
            };
            final ReconcileObserver observer = new ReconcileObserver() {
                @Override
                public void runFinished(final UUID runId, final RunOutcome outcome, final Instant start,
                                        final Instant end, final RunCounts counts) {
                    finished.add(new Finished(outcome, start, counts));
                }
            };
            lock = new JdbcRunLock(jdbc, settings.lockAtMostFor(), settings.lockAtLeastFor(), settings.runMargin(),
                    name, nanoTime);
            runner = new ReconcileRunner(store, reader, new ReconcileDecider(), observer, settings, nanoTime);
            scheduler = new ReconcileScheduler(lock, runner, () -> true);
        }

        private static void pause(final AtomicReference<Runnable> hook) {
            final Runnable pause = hook.get();
            if (pause != null) {
                pause.run();
            }
        }

        /**
         * One run under a lease of its own, released after; the lease row is then removed, standing for the
         * interval to the next firing (the release keeps the lease for its least hold). How it ended.
         */
        private RunOutcome runOnce() {
            final RunLease lease = lock.acquire().orElseThrow(() -> new AssertionError("no lease"));
            try {
                return runner.run(lease);
            } finally {
                lock.release(lease);
                jdbc.sql("DELETE FROM bulk_job_lock").update();
            }
        }
    }

    private static Instance instance(final String name) {
        return new Instance(name, LONG, System::nanoTime);
    }

    private static Instance shortInstance(final String name) {
        return new Instance(name, SHORT, System::nanoTime);
    }

    // ---------------------------------------------------------------- seeding and reading

    /**
     * An UNCONFIRMED row at SHARE_SENT, first and last UNCONFIRMED the interval given ago (five minutes by
     * default: past the settle delay, within the budget), at row version 3, with no ownership record (no resume).
     */
    private static UUID unconfirmed(final String age, final String park) {
        final UUID hearing = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, failure_code, failure_detail,
                                                            share_correlation_ids, first_unconfirmed_at,
                                                            last_unconfirmed_at, updated_at, row_version)
                        VALUES (:b, :h, 'UNCONFIRMED', 'SHARE_SENT', 1, 3, CAST(:t AS jsonb), CAST(:park AS text),
                                CAST(:detail AS text), ARRAY[CAST(:share AS text)], now() - CAST(:age AS interval),
                                now() - CAST(:age AS interval), now() - interval '10 minutes', 3)""")
                .param("b", BULK).param("h", hearing).param("t", TARGETS).param("park", park)
                .param("detail", park == null ? null : "kind=version").param("share", shareId(hearing))
                .param("age", age).update();
        return hearing;
    }

    private static UUID unconfirmed() {
        return unconfirmed("5 minutes", null);
    }

    private static String shareId(final UUID hearing) {
        return BULK + ":" + hearing + ":" + DAY + ":1:share";
    }

    private static Map<String, Object> row(final UUID hearing) {
        return client.sql("""
                        SELECT status, failure_code, row_version, claim_token IS NOT NULL AS claimed, inflight_slot
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    private static String batchStatus() {
        return client.sql("SELECT status FROM bulk_resulting WHERE bulk_id = :b").param("b", BULK)
                .query(String.class).single();
    }

    private static int shareReads() {
        return WIREMOCK.findAll(getRequestedFor(urlPathMatching(SHARE_RESULTS))).size();
    }

    /** The lease row: who holds it, and whether its times are those of the lease given. */
    private static Map<String, Object> leaseRow(final RunLease lease) {
        return client.sql("""
                        SELECT locked_by, locked_at = :at AND lock_until = :until AS same_times
                        FROM bulk_job_lock WHERE name = 'bulk-reconcile'""")
                .param("at", OffsetDateTime.ofInstant(lease.lockedAt(), ZoneOffset.UTC))
                .param("until", OffsetDateTime.ofInstant(lease.lockUntil(), ZoneOffset.UTC))
                .query().singleRow();
    }

    private static OffsetDateTime databaseNow() {
        return client.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
    }

    /** Waits, polling the database clock every 20 ms on the client given, until it has passed the instant. */
    private static void awaitDatabaseClockPast(final JdbcClient on, final Instant instant) {
        final OffsetDateTime at = OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
        while (!Boolean.TRUE.equals(on.sql("SELECT clock_timestamp() > :at").param("at", at)
                .query(Boolean.class).single())) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
    }

    private static void await(final CountDownLatch latch) {
        try {
            assertThat(latch.await(PATIENCE.toSeconds(), TimeUnit.SECONDS)).as("reached in time").isTrue();
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static <T> T result(final Future<T> future) throws Exception {
        return future.get(PATIENCE.toSeconds() * 2, TimeUnit.SECONDS);
    }

    /** 005's applier, as 005 builds it, with the judgement the test gives. */
    private static OutcomeTransactions.Result applied(final UUID hearing, final Decision decision) {
        final UUID eventId = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_event_inbox (event_id, event_name, correlation_id, bulk_id, hearing_id,
                                                      hearing_day, attempt, step)
                        VALUES (:e, :n, :c, :b, :h, CAST(:d AS date), 1, 'share')""")
                .param("e", eventId).param("n", SUCCESS_EVENT).param("c", shareId(hearing)).param("b", BULK)
                .param("h", hearing).param("d", DAY).update();
        return new JdbcOutcomeTransactions(client, new TransactionTemplate(transactionManager), Duration.ofMinutes(1),
                Duration.ofMinutes(1), new NoOpOutcomeEventObserver(), Clock.systemUTC(),
                new OutcomeRollup(client, new NoOpPipelineObserver()))
                .applyOnce(new KeptEventKey(eventId, SUCCESS_EVENT), (event, state) -> decision);
    }

    private static int version(final UUID hearing) {
        return client.sql("SELECT row_version FROM bulk_resulting_hearing WHERE hearing_id = :h").param("h", hearing)
                .query(Integer.class).single();
    }

    // ---------------------------------------------------------------- one at a time (sc 1, 2, 5)

    @Test
    @DisplayName("US6 sc 1: three instances' schedules firing together: exactly one runs, the others skip, and the "
            + "row is changed once")
    void schedules_firing_together_should_run_exactly_once() throws Exception {
        final UUID hearing = unconfirmed();
        final List<Instance> pods = List.of(instance("lock-a"), instance("lock-b"), instance("lock-c"));
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch othersBack = new CountDownLatch(2);
        // The one running holds its run open after its read until the other two firings have returned.
        pods.forEach(pod -> pod.afterRead.set(() -> awaitQuietly(othersBack)));
        try (ExecutorService firing = Executors.newFixedThreadPool(3)) {
            final List<Future<?>> fired = new ArrayList<>();
            for (final Instance pod : pods) {
                fired.add(firing.submit(() -> {
                    await(start);
                    pod.scheduler.fire();
                    othersBack.countDown();
                }));
            }
            start.countDown();
            for (final Future<?> one : fired) {
                result(one);
            }
        }

        assertThat(pods.stream().mapToInt(pod -> pod.finished.size()).sum()).as("exactly one run").isEqualTo(1);
        assertThat(shareReads()).as("the row read once").isEqualTo(1);
        assertThat(row(hearing)).containsEntry(STATUS, NOT_ELIGIBLE).containsEntry(ROW_VERSION, 4);
        assertThat(batchStatus()).as("rolled up once").isEqualTo("FAILED");
        assertThat(client.sql("SELECT count(*) FROM bulk_job_lock").query(Integer.class).single())
                .as("one lease row").isEqualTo(1);
    }

    @Test
    @DisplayName("US6 sc 2, SC-005: the running instance killed inside its change (connection ended before commit): "
            + "nothing half-applied; another runs once its lease lapses, no sooner, and makes the change whole")
    void an_instance_killed_mid_change_should_leave_nothing_half_applied_and_a_successor_runs_after_the_lapse()
            throws Exception {
        final UUID hearing = unconfirmed();
        final Instance dying = shortInstance("lock-dying");
        final Instance successor = instance("lock-successor");
        final CountDownLatch atCommit = new CountDownLatch(1);
        final CountDownLatch killed = new CountDownLatch(1);
        dying.beforeCommit.set(() -> {
            atCommit.countDown();
            awaitQuietly(killed);
        });
        final AtomicReference<RunLease> dyingLease = new AtomicReference<>();
        final RunOutcome dyingOutcome;
        try (ExecutorService pod = Executors.newSingleThreadExecutor()) {
            // Killed: its lease is never released.
            final Future<RunOutcome> run = pod.submit(() -> {
                dyingLease.set(dying.lock.acquire().orElseThrow());
                return dying.runner.run(dyingLease.get());
            });
            await(atCommit);
            assertThat(client.sql("""
                            SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity
                            WHERE application_name = 'lock-dying' AND pid <> pg_backend_pid()""")
                    .query(Integer.class).single()).as("the dying instance's connection ended").isEqualTo(1);
            killed.countDown();
            dyingOutcome = result(run);
        }

        assertThat(dyingOutcome).as("its run did not complete").isNotEqualTo(RunOutcome.COMPLETED);
        assertThat(row(hearing)).as("nothing half-applied: the row as it was").containsEntry(STATUS, STILL_UNCONFIRMED)
                .containsEntry(ROW_VERSION, 3);
        assertThat(batchStatus()).as("nor the batch's roll-up").isEqualTo("IN_PROGRESS");

        // The successor's schedule, firing every 200 ms, runs as soon as the lease lapses (at most lockAtMostFor,
        // 6 s, after it was taken), and not before; bounded by the patience, so a successor that never acquires
        // fails the case rather than hanging the build.
        final long until = System.nanoTime() + PATIENCE.toNanos();
        while (successor.finished.isEmpty()) {
            assertThat(System.nanoTime()).as("the successor ran within the patience").isLessThan(until);
            successor.scheduler.fire();
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200));
        }

        final Finished run = successor.finished.getFirst();
        assertThat(run.outcome()).isEqualTo(RunOutcome.COMPLETED);
        assertThat(run.start()).as("no sooner than the dead lease's lock_until (database clock)")
                .isAfterOrEqualTo(dyingLease.get().lockUntil());
        assertThat(Duration.between(dyingLease.get().lockedAt(), run.start()))
                .as("within lockAtMostFor and one firing interval of the dead lease (5 s slack on a loaded machine)")
                .isLessThanOrEqualTo(SHORT.lockAtMostFor().plusMillis(200).plusSeconds(5));
        assertThat(row(hearing)).containsEntry(STATUS, NOT_ELIGIBLE).containsEntry(ROW_VERSION, 4);
        assertThat(batchStatus()).isEqualTo("FAILED");
    }

    @Test
    @DisplayName("US6 sc 2, 5: a stale runner returning after another acquired lands no write (LEASE_LOST, cut off), "
            + "and its release leaves the successor's lease")
    void a_stale_runner_returning_after_another_acquired_should_land_nothing_and_leave_the_successors_lease()
            throws Exception {
        final UUID hearing = unconfirmed();
        final Instance stale = instance("lock-stale");
        final Instance successor = instance("lock-next");
        final CountDownLatch read = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        stale.afterRead.set(() -> {
            read.countDown();
            awaitQuietly(resume);
        });
        final RunOutcome staleOutcome;
        final RunLease next;
        try (ExecutorService pod = Executors.newSingleThreadExecutor()) {
            // Its release is made as the scheduler makes it, after the run; the lease row is left in place.
            final Future<RunOutcome> run = pod.submit(() -> {
                final RunLease lease = stale.lock.acquire().orElseThrow();
                try {
                    return stale.runner.run(lease);
                } finally {
                    stale.lock.release(lease);
                }
            });
            await(read);
            // The stale runner's lease lapses (moved into the past on the database clock); another acquires.
            client.sql("UPDATE bulk_job_lock SET lock_until = clock_timestamp() - interval '1 millisecond'").update();
            next = successor.lock.acquire().orElseThrow(() -> new AssertionError("the successor acquires"));
            assertThat(successor.runner.run(next)).isEqualTo(RunOutcome.COMPLETED);
            assertThat(row(hearing)).containsEntry(STATUS, NOT_ELIGIBLE).containsEntry(ROW_VERSION, 4);
            resume.countDown();
            staleOutcome = result(run);
        }

        assertThat(staleOutcome).as("the stale run is cut off at its change").isEqualTo(RunOutcome.CUT_OFF);
        assertThat(row(hearing)).as("its change landed nothing").containsEntry(ROW_VERSION, 4);
        assertThat(leaseRow(next)).as("its release left the successor's lease")
                .containsEntry("locked_by", next.lockedBy()).containsEntry("same_times", true);
        successor.lock.release(next);
    }

    // ---------------------------------------------------------------- the cutoff (sc 5)

    @Test
    @DisplayName("US6 sc 5: a change held across the cutoff by a test row lock: cut off by the cutoff on the database "
            + "clock, the row unchanged and carried forward, then changed by the next run")
    void a_change_held_across_the_cutoff_should_be_cut_off_and_carried_forward() throws SQLException {
        final UUID hearing = unconfirmed();
        final Instance pod = shortInstance("lock-held");
        final RunOutcome outcome;
        final OffsetDateTime ended;
        final RunLease lease;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement lockRow = holder.prepareStatement(
                    "SELECT 1 FROM bulk_resulting_hearing WHERE hearing_id = ? FOR UPDATE")) {
                lockRow.setObject(1, hearing);
                lockRow.executeQuery().close();
            }
            lease = pod.lock.acquire().orElseThrow();
            try {
                outcome = pod.runner.run(lease);
                ended = databaseNow();
            } finally {
                holder.rollback();
                pod.lock.release(lease);
            }
        }

        assertThat(outcome).isEqualTo(RunOutcome.CUT_OFF);
        assertThat(ended).as("ended by the cutoff plus 1.5 s on the database clock")
                .isBefore(OffsetDateTime.ofInstant(lease.cutoff(), ZoneOffset.UTC).plus(Duration.ofMillis(1500)));
        assertThat(pod.finished.getFirst().counts().carriedForward()).as("carried forward").isEqualTo(1);
        assertThat(row(hearing)).containsEntry(STATUS, STILL_UNCONFIRMED).containsEntry(ROW_VERSION, 3);

        client.sql("DELETE FROM bulk_job_lock").update();
        assertThat(instance("lock-next").runOnce()).isEqualTo(RunOutcome.COMPLETED);
        assertThat(row(hearing)).containsEntry(STATUS, NOT_ELIGIBLE);
    }

    @Test
    @DisplayName("US6 sc 5: a pause after the change's last statement past the cutoff: its commit refused (BR001), "
            + "the run cut off, nothing landed and the row carried forward")
    void a_pause_before_commit_past_the_cutoff_should_land_nothing() {
        final UUID hearing = unconfirmed();
        final Instance pod = shortInstance("lock-paused");
        final AtomicReference<RunLease> held = new AtomicReference<>();
        // Polled on the change's own connection (the fence's client joins its transaction), so it is never idle.
        pod.beforeCommit.set(() -> awaitDatabaseClockPast(pod.jdbc, held.get().cutoff()));
        final RunLease lease = pod.lock.acquire().orElseThrow();
        held.set(lease);
        final RunOutcome outcome;
        try {
            outcome = pod.runner.run(lease);
        } finally {
            pod.lock.release(lease);
        }

        assertThat(outcome).isEqualTo(RunOutcome.CUT_OFF);
        assertThat(pod.finished.getFirst().counts().carriedForward()).isEqualTo(1);
        assertThat(pod.finished.getFirst().counts().settledByStatus()).as("nothing counted as settled").isEmpty();
        assertThat(row(hearing)).containsEntry(STATUS, STILL_UNCONFIRMED).containsEntry(ROW_VERSION, 3);
        assertThat(batchStatus()).isEqualTo("IN_PROGRESS");
    }

    @Test
    @DisplayName("US6 sc 5: a read returned after the cutoff (held at the reader's pause point) is never acted on "
            + "nor counted: cut off, the row unchanged and carried forward")
    void a_read_delayed_past_the_cutoff_should_never_be_acted_on() {
        final UUID hearing = unconfirmed();
        final Instance pod = shortInstance("lock-late-read");
        final AtomicReference<RunLease> held = new AtomicReference<>();
        pod.afterRead.set(() -> awaitDatabaseClockPast(client, held.get().cutoff()));
        final RunLease lease = pod.lock.acquire().orElseThrow();
        held.set(lease);
        final RunOutcome outcome;
        try {
            outcome = pod.runner.run(lease);
        } finally {
            pod.lock.release(lease);
        }

        assertThat(outcome).isEqualTo(RunOutcome.CUT_OFF);
        final RunCounts counts = pod.finished.getFirst().counts();
        assertThat(counts.readsRefused()).as("the refused read not counted: returned after the cutoff").isZero();
        assertThat(counts.carriedForward()).isEqualTo(1);
        assertThat(row(hearing)).containsEntry(STATUS, STILL_UNCONFIRMED).containsEntry(ROW_VERSION, 3);
    }

    @Test
    @DisplayName("FR-010: deadlines are judged on the database clock and on two readings of the monotonic clock, so "
            + "an instance clock offset (ten minutes on every reading here) cancels out: nothing given up or settled "
            + "early, and the run's start is the database's time")
    void an_instance_clock_offset_should_cancel_out_and_decide_nothing_early() {
        WIREMOCK.stubFor(get(urlPathMatching(SHARE_RESULTS)).willReturn(okJson("{\"resultLines\": []}")));
        // Its deadline D one minute ahead on the database clock: past it on an instance clock ten minutes ahead,
        // were D judged on it; the run judges D on the database clock and measures time left as the difference
        // of two monotonic readings, where the offset cancels out.
        final UUID nearDeadline = unconfirmed("29 minutes", null);
        // Parked CONFLICT_PENDING 30 s ago: within the 60 s settle delay.
        final UUID withinDelay = unconfirmed("30 seconds", "CONFLICT_PENDING");
        final Instance pod = new Instance("lock-ahead", LONG, () -> System.nanoTime() + TEN_MINUTES);

        assertThat(pod.runOnce()).isEqualTo(RunOutcome.COMPLETED);

        assertThat(row(nearDeadline)).as("not given up before D").containsEntry(STATUS, STILL_UNCONFIRMED)
                .containsEntry(ROW_VERSION, 3);
        assertThat(row(withinDelay)).as("not CONFLICT within the settle delay").containsEntry(STATUS, STILL_UNCONFIRMED)
                .containsEntry(ROW_VERSION, 3);
        assertThat(pod.finished.getFirst().start()).as("the run's start is the database's time, not ten minutes on")
                .isBefore(databaseNow().toInstant().plusSeconds(60));
    }

    // ---------------------------------------------------------------- losing to the pipeline (sc 3)

    @Test
    @DisplayName("US6 sc 3: 005's applier records a late share success while reconcile judges the row: reconcile's "
            + "change loses, the success stands, and the next run leaves it alone")
    void an_outcome_applied_while_reconcile_judges_should_win() {
        final UUID hearing = unconfirmed();
        final Instance pod = instance("lock-late-success");
        pod.afterRead.set(() -> assertThat(applied(hearing, new Decision.LateSuccess(version(hearing))))
                .isEqualTo(OutcomeTransactions.Result.DONE));

        assertThat(pod.runOnce()).isEqualTo(RunOutcome.COMPLETED);

        assertThat(pod.finished.getFirst().counts().carriedForward()).as("reconcile's change lost").isEqualTo(1);
        assertThat(row(hearing)).containsEntry(STATUS, "SUCCESS").containsEntry(ROW_VERSION, 4);
        pod.afterRead.set(null);
        assertThat(pod.runOnce()).isEqualTo(RunOutcome.COMPLETED);
        assertThat(shareReads()).as("a final row is not read again").isEqualTo(1);
        assertThat(row(hearing)).containsEntry(STATUS, "SUCCESS").containsEntry(ROW_VERSION, 4);
    }

    @Test
    @DisplayName("US6 sc 3: 005 parks the row again while reconcile judges it: reconcile's change loses and the row "
            + "is judged again by the next run")
    void a_row_changed_by_005_and_still_unconfirmed_should_be_judged_again_next_run() {
        final UUID hearing = unconfirmed();
        final Instance pod = instance("lock-park");
        pod.afterRead.set(() -> assertThat(applied(hearing, new Decision.Park(version(hearing), "CONFLICT_PENDING",
                "kind=version"))).isEqualTo(OutcomeTransactions.Result.DONE));

        assertThat(pod.runOnce()).isEqualTo(RunOutcome.COMPLETED);

        assertThat(pod.finished.getFirst().counts().carriedForward()).as("reconcile's change lost").isEqualTo(1);
        assertThat(row(hearing)).containsEntry(STATUS, STILL_UNCONFIRMED).containsEntry("failure_code", "CONFLICT_PENDING")
                .containsEntry(ROW_VERSION, 4);
        pod.afterRead.set(null);
        assertThat(pod.runOnce()).isEqualTo(RunOutcome.COMPLETED);
        assertThat(shareReads()).as("read again by the next run").isEqualTo(2);
        assertThat(row(hearing)).as("and judged on what it reads then").containsEntry(STATUS, NOT_ELIGIBLE)
                .containsEntry(ROW_VERSION, 5);
    }

    @Test
    @DisplayName("US6 sc 3: a late attendance confirmation (005) and a worker's claim (004) while reconcile judges the "
            + "row: reconcile's change loses, the claim and its slot stand, and the next run does not read the row")
    void a_worker_claim_while_reconcile_judges_should_win() {
        final UUID hearing = unconfirmed();
        final Instance pod = instance("lock-claim");
        final JdbcHearingRows rows = new JdbcHearingRows(client, new TransactionTemplate(transactionManager),
                new JdbcHearingRows.Settings(Duration.ofMinutes(2), Duration.ofMinutes(1), Duration.ofMinutes(5),
                        Duration.ofSeconds(2), Duration.ofSeconds(5), 10),
                new NoOpPipelineObserver(), new JdbcDraftOwners(client));
        pod.afterRead.set(() -> {
            assertThat(applied(hearing, new Decision.ConfirmAttendance(DEFENDANT, version(hearing))))
                    .isEqualTo(OutcomeTransactions.Result.DONE);
            assertThat(rows.claim("worker-it", 10, Set.of(BULK))).as("the worker claims it").hasSize(1);
        });

        assertThat(pod.runOnce()).isEqualTo(RunOutcome.COMPLETED);

        assertThat(pod.finished.getFirst().counts().carriedForward()).as("reconcile's change lost").isEqualTo(1);
        assertThat(row(hearing)).containsEntry(STATUS, "IN_PROGRESS").containsEntry("claimed", true)
                .containsEntry("inflight_slot", 1);
        pod.afterRead.set(null);
        assertThat(pod.runOnce()).isEqualTo(RunOutcome.COMPLETED);
        assertThat(shareReads()).as("an IN_PROGRESS row is not reconcile's to read").isEqualTo(1);
    }

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            latch.await(PATIENCE.toSeconds(), TimeUnit.SECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}

package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.batch.Fenced;
import uk.gov.hmcts.cp.bulkresulting.batch.RunFence;
import uk.gov.hmcts.cp.bulkresulting.config.ReconcileConfiguration;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.scheduling.JdbcRunLock;

/**
 * The fence around each change of a reconcile run (006 FR-006, FR-009; plan.md, Run, lock and fence,
 * Change fence): a change under its own lease commits; one whose lease was taken over, or whose lease
 * row is gone, is cut off before it writes; one whose commit starts after the cutoff is refused by V5's
 * check ({@code BR001}) and lands nothing; the three timeouts are the time left; a successor's
 * acquisition waits for a change holding the lease row; a deadlock or serialisation failure is retried
 * in a new fenced transaction up to three times while time is left; any other failure is
 * {@code Failed}; and another writer's write in the same window is never refused. No Spring context:
 * one schema migrated by Flyway from V1. Every fixture is synthetic.
 */
@Testcontainers
class RunFenceIT {

    private static final String SCHEMA = "run_fence";
    private static final UUID USER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000601");
    private static final UUID FIRST = UUID.fromString("a0000000-0000-4000-8000-000000000601");
    private static final UUID SECOND = UUID.fromString("a0000000-0000-4000-8000-000000000602");
    private static final LocalDate DAY = LocalDate.parse("2026-12-01");
    private static final String MARK_SQL = "UPDATE bulk_resulting_hearing SET failure_detail = :d WHERE hearing_id = :h";
    private static final String DETAIL_PARAM = "d";
    private static final String HEARING = "h";
    private static final String FENCED_VALUE = "fenced";
    private static final String EXPECTED_CUT_OFF = "expected CutOff";
    private static final int RETRIES = 3;
    private static final int FIRST_ATTEMPT = 1;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static String url;
    private static DataSource dataSource;
    private static JdbcClient client;

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(SCHEMA).locations("classpath:db/migration").load().migrate();
        url = POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA;
        dataSource = new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
        client = JdbcClient.create(dataSource);
        client.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode, batch_ref)
                        VALUES (:b, :u, 'hash', :c, :d, :d, CAST('[]' AS jsonb), 'NOT_PRESENT',
                                CAST('{"firstName": "Synthetic"}' AS jsonb), 'IN_PROGRESS', 2, 'enforce', NULL)""")
                .param("b", BULK).param("u", USER).param("c", COURT).param("d", DAY).update();
        for (final UUID hearing : List.of(FIRST, SECOND)) {
            client.sql("""
                            INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt,
                                                                first_unconfirmed_at, last_unconfirmed_at, row_version)
                            VALUES (:b, :h, 'UNCONFIRMED', 'SHARE_SENT', 1, now(), now(), 1)""")
                    .param("b", BULK).param(HEARING, hearing).update();
        }
    }

    @BeforeEach
    void reset() {
        client.sql("DELETE FROM bulk_job_lock").update();
        client.sql("UPDATE bulk_resulting_hearing SET failure_detail = NULL").update();
    }

    // ---------------------------------------------------------------- helpers

    private static RunLease lease(final Duration most, final Duration margin) {
        return new JdbcRunLock(JdbcClient.create(dataSource), most, Duration.ofMillis(1), margin, "pod-a",
                System::nanoTime).acquire().orElseThrow(() -> new AssertionError("no lease"));
    }

    private static RunFence fence() {
        return new RunFence(JdbcClient.create(dataSource),
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)), System::nanoTime);
    }

    private static String detail(final UUID hearing) {
        return client.sql("SELECT failure_detail FROM bulk_resulting_hearing WHERE hearing_id = :h")
                .param(HEARING, hearing).query(String.class).optional().orElse(null);
    }

    private static int mark(final JdbcClient jdbc, final UUID hearing, final String value) {
        return jdbc.sql(MARK_SQL).param(DETAIL_PARAM, value).param(HEARING, hearing).update();
    }

    private static Instant databaseNow() {
        return client.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
    }

    /** Runs the change, turning anything it throws into an assertion failure. */
    private static <T> Fenced<T> fenced(final RunFence fence, final RunLease lease,
                                        final Function<JdbcClient, T> work) {
        final AtomicReference<Fenced<T>> result = new AtomicReference<>();
        final Throwable thrown = catchThrowable(() -> result.set(fence.run(lease, work)));
        assertThat(thrown).as("the fence answers, it does not throw").isNull();
        return result.get();
    }

    private static void sleepUntil(final long nanos) throws InterruptedException {
        final long left = nanos - System.nanoTime();
        if (left > 0) {
            TimeUnit.NANOSECONDS.sleep(left);
        }
    }

    /** A fence that, before committing, waits until the given monotonic time. */
    private static final class PausingFence extends RunFence {

        private final long until;

        private PausingFence(final long until) {
            this(until, new TransactionTemplate(new DataSourceTransactionManager(dataSource)));
        }

        private PausingFence(final long until, final TransactionTemplate transactions) {
            super(JdbcClient.create(dataSource), transactions, System::nanoTime);
            this.until = until;
        }

        @Override
        protected void pauseAt(final PausePoint point) {
            try {
                sleepUntil(until);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }
    }

    // ---------------------------------------------------------------- cases

    @Test
    @DisplayName("A change under its own lease commits")
    void a_change_under_a_matching_lease_should_commit() {
        final RunLease lease = lease(Duration.ofMinutes(4), Duration.ofSeconds(30));

        final Fenced<Integer> result = fenced(fence(), lease, jdbc -> mark(jdbc, FIRST, FENCED_VALUE));

        assertThat(result).isEqualTo(new Fenced.Done<>(1));
        assertThat(detail(FIRST)).isEqualTo(FENCED_VALUE);
    }

    @Test
    @DisplayName("The lease taken over (locked_by changed by SQL): cut off before any write")
    void a_change_whose_lease_was_taken_over_should_be_cut_off_before_it_writes() {
        final RunLease lease = lease(Duration.ofMinutes(4), Duration.ofSeconds(30));
        client.sql("UPDATE bulk_job_lock SET locked_by = 'pod-b/successor'").update();
        final AtomicBoolean ran = new AtomicBoolean();

        final Fenced<Integer> result = fenced(fence(), lease, jdbc -> {
            ran.set(true);
            return mark(jdbc, FIRST, FENCED_VALUE);
        });

        assertThat(result).as(EXPECTED_CUT_OFF).isEqualTo(new Fenced.CutOff<>(Fenced.Reason.LEASE_LOST));
        assertThat(ran).as("the change ran").isFalse();
        assertThat(detail(FIRST)).isNull();
    }

    @Test
    @DisplayName("The same owner with lock_until changed (by SQL): cut off before any write")
    void a_change_whose_lease_end_was_changed_should_be_cut_off_before_it_writes() {
        final RunLease lease = lease(Duration.ofMinutes(4), Duration.ofSeconds(30));
        client.sql("UPDATE bulk_job_lock SET lock_until = lock_until + interval '1 minute'").update();
        final AtomicBoolean ran = new AtomicBoolean();

        final Fenced<Integer> result = fenced(fence(), lease, jdbc -> {
            ran.set(true);
            return mark(jdbc, FIRST, FENCED_VALUE);
        });

        assertThat(result).as(EXPECTED_CUT_OFF).isEqualTo(new Fenced.CutOff<>(Fenced.Reason.LEASE_LOST));
        assertThat(ran).as("the change ran").isFalse();
        assertThat(detail(FIRST)).isNull();
    }

    @Test
    @DisplayName("The cutoff and the three timeouts end with the fenced transaction: the session keeps none")
    void the_cutoff_and_timeouts_should_end_with_the_fenced_transaction() {
        final RunLease lease = lease(Duration.ofMinutes(4), Duration.ofSeconds(30));
        try (SingleConnectionDataSource single = new SingleConnectionDataSource(url, POSTGRES.getUsername(),
                POSTGRES.getPassword(), true)) {
            final JdbcClient session = JdbcClient.create(single);
            final RunFence fence = new RunFence(session,
                    new TransactionTemplate(new DataSourceTransactionManager(single)), System::nanoTime);

            assertThat(fenced(fence, lease, jdbc -> mark(jdbc, FIRST, FENCED_VALUE))).isEqualTo(new Fenced.Done<>(1));

            final Map<String, Object> after = session.sql("""
                            SELECT current_setting('bulkresulting.run_cutoff', true) AS cutoff,
                                   current_setting('lock_timeout') AS lock_timeout,
                                   current_setting('statement_timeout') AS statement_timeout,
                                   current_setting('idle_in_transaction_session_timeout') AS idle_timeout""")
                    .query().singleRow();
            assertThat(after).as("the same session after the fenced transaction")
                    .containsEntry("lock_timeout", "0").containsEntry("statement_timeout", "0")
                    .containsEntry("idle_timeout", "0").containsEntry("cutoff", "");
        }
    }

    @Test
    @DisplayName("No lease row: cut off before any write")
    void a_change_with_no_lease_row_should_be_cut_off() {
        final RunLease lease = lease(Duration.ofMinutes(4), Duration.ofSeconds(30));
        client.sql("DELETE FROM bulk_job_lock").update();

        final Fenced<Integer> result = fenced(fence(), lease, jdbc -> mark(jdbc, FIRST, FENCED_VALUE));

        assertThat(result).as(EXPECTED_CUT_OFF).isEqualTo(new Fenced.CutOff<>(Fenced.Reason.LEASE_LOST));
        assertThat(detail(FIRST)).isNull();
    }

    @Test
    @DisplayName("A commit starting after the cutoff (paused after the last statement) is refused with BR001")
    void a_commit_starting_after_the_cutoff_should_be_refused_and_land_nothing() {
        // Half the time left spent in a statement, so the pause past the cutoff stays inside the idle timeout.
        final RunLease lease = lease(Duration.ofSeconds(6), Duration.ofSeconds(2));
        final RunFence fence = new PausingFence(lease.cutoffNanos() + Duration.ofMillis(800).toNanos());

        final Fenced<Integer> result = fenced(fence, lease, jdbc -> {
            jdbc.sql("SELECT pg_sleep(2)").query().listOfRows();
            return mark(jdbc, FIRST, FENCED_VALUE);
        });

        assertThat(result).as(EXPECTED_CUT_OFF).isEqualTo(new Fenced.CutOff<>(Fenced.Reason.COMMIT_REFUSED));
        assertThat(detail(FIRST)).isNull();
    }

    @Test
    @DisplayName("lock_timeout, statement_timeout and idle_in_transaction_session_timeout are the time left")
    void the_three_timeouts_should_be_the_time_left_and_the_cutoff_set() {
        final RunLease lease = lease(Duration.ofMinutes(4), Duration.ofSeconds(30));
        final long leftAtStart = Duration.between(databaseNow(), lease.cutoff()).toMillis();

        final Fenced<Map<String, Object>> result = fenced(fence(), lease, jdbc -> jdbc.sql("""
                        SELECT (SELECT setting::bigint FROM pg_settings WHERE name = 'lock_timeout') AS lock_ms,
                               (SELECT setting::bigint FROM pg_settings WHERE name = 'statement_timeout') AS statement_ms,
                               (SELECT setting::bigint FROM pg_settings
                                WHERE name = 'idle_in_transaction_session_timeout') AS idle_ms,
                               NULLIF(current_setting('bulkresulting.run_cutoff', true), '')::timestamptz AS cutoff""")
                .query().singleRow());

        assertThat(result).isInstanceOf(Fenced.Done.class);
        final Map<String, Object> settings = ((Fenced.Done<Map<String, Object>>) result).value();
        assertThat(settings.values().stream().map(String::valueOf).collect(Collectors.toList()))
                .as("timeouts and cutoff set").doesNotContain("0", "null");
        for (final String timeout : List.of("lock_ms", "statement_ms", "idle_ms")) {
            assertThat(((Number) settings.get(timeout)).longValue()).as(timeout)
                    .isBetween(leftAtStart - 10_000, leftAtStart);
        }
        assertThat(((Timestamp) settings.get("cutoff")).toInstant()).isEqualTo(lease.cutoff());
    }

    @Test
    @DisplayName("A successor's acquire while a change holds the lease row FOR SHARE waits until it ends")
    void a_successors_acquire_should_wait_for_a_change_holding_the_lease_row() throws Exception {
        // The lease lapses (1 s) while the change is still open: a negative margin puts the cutoff 5 s
        // after it, standing for a change whose commit stalls past the lease's end.
        final RunLease lease = lease(Duration.ofSeconds(1), Duration.ofSeconds(-5));
        final CountDownLatch holding = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final AtomicReference<Instant> lastStatement = new AtomicReference<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            final Future<Fenced<Integer>> change = executor.submit(() -> fence().run(lease, jdbc -> {
                holding.countDown();
                await(finish);
                lastStatement.set(jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single()
                        .toInstant());
                return mark(jdbc, FIRST, FENCED_VALUE);
            }));
            assertThat(holding.await(10, TimeUnit.SECONDS)).isTrue();
            final Future<Optional<RunLease>> successor = executor.submit(() -> new JdbcRunLock(
                    JdbcClient.create(dataSource), Duration.ofMinutes(4), Duration.ofMillis(1), Duration.ofSeconds(30),
                    "pod-b", System::nanoTime).acquire());
            TimeUnit.MILLISECONDS.sleep(2_000);

            assertThat(successor.isDone()).as("the successor waits while the change holds the lease row").isFalse();

            finish.countDown();
            assertThat(change.get(30, TimeUnit.SECONDS)).isEqualTo(new Fenced.Done<>(1));
            final RunLease next = successor.get(30, TimeUnit.SECONDS)
                    .orElseThrow(() -> new AssertionError("expected the successor to acquire once the change ended"));
            assertThat(next.lockedAt()).as("the successor's locked_at").isAfter(lastStatement.get());
        }
    }

    @Test
    @DisplayName("A deadlock (40P01) forced by two connections is retried in a new fenced transaction")
    void a_deadlock_should_be_retried_in_a_new_fenced_transaction() throws Exception {
        final RunLease lease = lease(Duration.ofMinutes(4), Duration.ofSeconds(30));
        final AtomicInteger attempts = new AtomicInteger();
        final CountDownLatch secondLocked = new CountDownLatch(1);
        final CountDownLatch otherHolds = new CountDownLatch(1);
        try (Connection other = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
             ExecutorService executor = Executors.newSingleThreadExecutor()) {
            other.setAutoCommit(false);
            try (Statement statement = other.createStatement()) {
                statement.execute("SET deadlock_timeout = '10s'");
            }
            markOther(other, FIRST);
            final Future<?> otherWaits = executor.submit(() -> {
                await(secondLocked);
                try {
                    otherHolds.countDown();
                    markOther(other, SECOND);
                    other.commit();
                } catch (final SQLException failed) {
                    throw new IllegalStateException(failed);
                }
                return null;
            });

            final Fenced<Integer> result = fenced(fence(), lease, jdbc -> {
                if (attempts.incrementAndGet() == FIRST_ATTEMPT) {
                    jdbc.sql("SET LOCAL deadlock_timeout = '200ms'").update();
                    mark(jdbc, SECOND, FENCED_VALUE);
                    secondLocked.countDown();
                    await(otherHolds);
                    awaitLockWait(jdbc);
                }
                return mark(jdbc, FIRST, FENCED_VALUE);
            });

            otherWaits.get(30, TimeUnit.SECONDS);
            assertThat(attempts).as("attempts").hasValue(2);
            assertThat(result).isEqualTo(new Fenced.Done<>(1));
            assertThat(detail(FIRST)).isEqualTo(FENCED_VALUE);
            assertThat(detail(SECOND)).isEqualTo("other");
        }
    }

    @Test
    @DisplayName("A serialisation failure (40001) every time: retried 3 times, then Failed")
    void a_serialisation_failure_every_time_should_be_retried_three_times_then_fail() {
        final RunLease lease = lease(Duration.ofMinutes(4), Duration.ofSeconds(30));
        final AtomicInteger attempts = new AtomicInteger();

        final Fenced<Integer> result = fenced(fence(), lease, jdbc -> {
            attempts.incrementAndGet();
            mark(jdbc, FIRST, FENCED_VALUE);
            return raise(jdbc, "40001");
        });

        assertThat(attempts).as("attempts").hasValue(1 + RETRIES);
        assertThat(result).isEqualTo(new Fenced.Failed<>("40001"));
        assertThat(detail(FIRST)).isNull();
    }

    @Test
    @DisplayName("A deadlock once no time is left before the cutoff (monotonic clock) is not retried: cut off")
    void a_deadlock_with_no_time_left_should_not_be_retried() {
        final RunLease lease = lease(Duration.ofMinutes(4), Duration.ofSeconds(30));
        final AtomicLong skew = new AtomicLong();
        final RunFence fence = new RunFence(JdbcClient.create(dataSource),
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)),
                () -> System.nanoTime() + skew.get());
        final AtomicInteger attempts = new AtomicInteger();

        final Fenced<Integer> result = fenced(fence, lease, jdbc -> {
            attempts.incrementAndGet();
            skew.set(Duration.ofMinutes(5).toNanos());
            return raise(jdbc, "40P01");
        });

        assertThat(attempts).as("attempts").hasValue(1);
        assertThat(result).as(EXPECTED_CUT_OFF).isEqualTo(new Fenced.CutOff<>(Fenced.Reason.NO_TIME_LEFT));
    }

    @Test
    @Timeout(30)
    @DisplayName("A lock wait reaching the cutoff (lock_timeout, 55P03) is cut off as TIMED_OUT, and nothing lands")
    void a_lock_wait_reaching_the_cutoff_should_be_cut_off_as_timed_out() throws Exception {
        final RunLease lease = lease(Duration.ofSeconds(3), Duration.ofSeconds(1));
        try (Connection other = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword())) {
            other.setAutoCommit(false);
            markOther(other, SECOND);

            // statement_timeout off for this change, so only the lock_timeout the fence set can end the wait.
            final Fenced<Integer> result = fenced(fence(), lease, jdbc -> {
                mark(jdbc, FIRST, FENCED_VALUE);
                jdbc.sql("SET LOCAL statement_timeout = 0").update();
                return mark(jdbc, SECOND, FENCED_VALUE);
            });

            other.rollback();
            assertThat(result).as(EXPECTED_CUT_OFF).isEqualTo(new Fenced.CutOff<>(Fenced.Reason.TIMED_OUT));
        }
        assertThat(detail(FIRST)).isNull();
        assertThat(detail(SECOND)).isNull();
    }

    @Test
    @DisplayName("A statement running past the cutoff (statement_timeout, 57014) is cut off as TIMED_OUT")
    void a_statement_running_past_the_cutoff_should_be_cut_off_as_timed_out() {
        final RunLease lease = lease(Duration.ofSeconds(3), Duration.ofSeconds(1));

        final Fenced<Integer> result = fenced(fence(), lease, jdbc -> {
            mark(jdbc, FIRST, FENCED_VALUE);
            jdbc.sql("SELECT pg_sleep(10)").query().listOfRows();
            return 1;
        });

        assertThat(result).as(EXPECTED_CUT_OFF).isEqualTo(new Fenced.CutOff<>(Fenced.Reason.TIMED_OUT));
        assertThat(detail(FIRST)).isNull();
    }

    @Test
    @DisplayName("A real idle-in-transaction kill (25P03) is cut off as TIMED_OUT, not Failed, and nothing lands")
    void an_idle_in_transaction_kill_should_be_cut_off_as_timed_out() {
        final RunLease lease = lease(Duration.ofSeconds(3), Duration.ofSeconds(1));

        // The session idles inside the change past its idle_in_transaction_session_timeout (the ~2 s left),
        // so the server ends it; the next statement then fails on the dead connection.
        final Fenced<Integer> result = fenced(fence(), lease, jdbc -> {
            mark(jdbc, FIRST, FENCED_VALUE);
            sleep(3_000);
            return mark(jdbc, SECOND, FENCED_VALUE);
        });

        assertThat(result).as(EXPECTED_CUT_OFF).isEqualTo(new Fenced.CutOff<>(Fenced.Reason.TIMED_OUT));
        assertThat(detail(FIRST)).isNull();
        assertThat(detail(SECOND)).isNull();
    }

    @Test
    @DisplayName("No time left on the database clock, though the monotonic clock shows some: cut off before any write")
    void no_time_left_on_the_database_clock_should_be_cut_off_before_the_change_runs() throws Exception {
        final RunLease lease = lease(Duration.ofSeconds(1), Duration.ofMillis(500));
        sleepUntil(System.nanoTime() + Duration.ofMillis(800).toNanos());
        final RunFence fence = new RunFence(JdbcClient.create(dataSource),
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)),
                () -> System.nanoTime() - Duration.ofMinutes(10).toNanos());
        final AtomicBoolean ran = new AtomicBoolean();

        final Fenced<Integer> result = fenced(fence, lease, jdbc -> {
            ran.set(true);
            return mark(jdbc, FIRST, FENCED_VALUE);
        });

        assertThat(result).as(EXPECTED_CUT_OFF).isEqualTo(new Fenced.CutOff<>(Fenced.Reason.NO_TIME_LEFT));
        assertThat(ran).as("the change ran").isFalse();
        assertThat(detail(FIRST)).isNull();
    }

    @Test
    @DisplayName("A database failure with no SQLSTATE in its causes is Failed with none, and nothing lands")
    void a_database_failure_with_no_sql_state_should_be_failed_with_none() {
        final RunLease lease = lease(Duration.ofMinutes(4), Duration.ofSeconds(30));

        final Fenced<Integer> result = fenced(fence(), lease, jdbc -> {
            mark(jdbc, FIRST, FENCED_VALUE);
            throw new DataRetrievalFailureException("synthetic");
        });

        assertThat(result).isEqualTo(new Fenced.Failed<>(null));
        assertThat(detail(FIRST)).isNull();
    }

    @Test
    @DisplayName("The first SQLSTATE in the cause chain classifies: a deadlock state below another state is not retried")
    void the_first_sql_state_in_the_cause_chain_should_classify_the_failure() {
        final RunLease lease = lease(Duration.ofMinutes(4), Duration.ofSeconds(30));
        final AtomicInteger attempts = new AtomicInteger();

        final Fenced<Integer> result = fenced(fence(), lease, jdbc -> {
            attempts.incrementAndGet();
            mark(jdbc, FIRST, FENCED_VALUE);
            throw new DataRetrievalFailureException("synthetic",
                    new SQLException("synthetic", "23505", new SQLException("synthetic below", "40P01")));
        });

        assertThat(result).isEqualTo(new Fenced.Failed<>("23505"));
        assertThat(attempts).as("no retry for the deadlock state below").hasValue(1);
        assertThat(detail(FIRST)).isNull();
    }

    @Test
    @DisplayName("Any other SQL failure is Failed, and nothing lands")
    void any_other_sql_failure_should_be_failed() {
        final RunLease lease = lease(Duration.ofMinutes(4), Duration.ofSeconds(30));

        final Fenced<Integer> result = fenced(fence(), lease, jdbc -> {
            mark(jdbc, FIRST, FENCED_VALUE);
            return jdbc.sql("UPDATE bulk_resulting_hearing SET status = 'NOT_A_STATUS' WHERE hearing_id = :h")
                    .param(HEARING, SECOND).update();
        });

        assertThat(result).isEqualTo(new Fenced.Failed<>("23514"));
        assertThat(detail(FIRST)).isNull();
    }

    @Test
    @DisplayName("Another writer's write in the same window (no setting) is never refused")
    void another_writers_write_past_the_cutoff_should_never_be_refused() throws Exception {
        final RunLease lease = lease(Duration.ofMillis(1_500), Duration.ofMillis(500));
        final RunFence fence = new PausingFence(lease.cutoffNanos() + Duration.ofMillis(200).toNanos());
        final CompletableFuture<Fenced<Integer>> change = CompletableFuture.supplyAsync(() -> fence.run(lease, jdbc -> {
            jdbc.sql("SELECT pg_sleep(0.6)").query().listOfRows();
            return mark(jdbc, FIRST, FENCED_VALUE);
        }));
        sleepUntil(lease.cutoffNanos() + Duration.ofMillis(100).toNanos());

        final Throwable refused = catchThrowable(() -> mark(client, SECOND, "other writer"));

        assertThat(refused).as("the other writer's write").isNull();
        assertThat(detail(SECOND)).isEqualTo("other writer");
        assertThat(change.get(30, TimeUnit.SECONDS)).as(EXPECTED_CUT_OFF).isInstanceOf(Fenced.CutOff.class);
    }

    @Test
    @DisplayName("Inside an open outer transaction the change does not join it: Done means committed at once")
    void a_change_inside_an_outer_transaction_should_commit_on_its_own() {
        final RunLease lease = lease(Duration.ofMinutes(4), Duration.ofSeconds(30));
        final PlatformTransactionManager manager = new DataSourceTransactionManager(dataSource);
        final RunFence fence = new RunFence(JdbcClient.create(dataSource), ReconcileConfiguration.fenceTransactions(manager),
                System::nanoTime);
        final AtomicReference<Fenced<Integer>> result = new AtomicReference<>();
        final AtomicReference<String> seenOutside = new AtomicReference<>();

        new TransactionTemplate(manager).executeWithoutResult(outer -> {
            result.set(fenced(fence, lease, jdbc -> mark(jdbc, FIRST, FENCED_VALUE)));
            seenOutside.set(detailOutside(FIRST));
            outer.setRollbackOnly();
        });

        assertThat(result.get()).isEqualTo(new Fenced.Done<>(1));
        assertThat(seenOutside.get()).as("the write, seen from outside while the outer transaction is open")
                .isEqualTo(FENCED_VALUE);
        assertThat(detail(FIRST)).as("the write, after the outer transaction rolled back").isEqualTo(FENCED_VALUE);
    }

    @Test
    @DisplayName("Inside an open outer transaction the cutoff is checked at the change's own commit (BR001)")
    void a_change_inside_an_outer_transaction_should_meet_the_cutoff_at_its_own_commit() {
        final RunLease lease = lease(Duration.ofSeconds(6), Duration.ofSeconds(2));
        final PlatformTransactionManager manager = new DataSourceTransactionManager(dataSource);
        final RunFence fence = new PausingFence(lease.cutoffNanos() + Duration.ofMillis(800).toNanos(),
                ReconcileConfiguration.fenceTransactions(manager));
        final AtomicReference<Fenced<Integer>> result = new AtomicReference<>();

        // Half the time left spent in a statement, so the pause past the cutoff stays inside the idle timeout.
        final Throwable outerFailure = catchThrowable(() -> new TransactionTemplate(manager).executeWithoutResult(outer -> {
            result.set(fenced(fence, lease, jdbc -> {
                jdbc.sql("SELECT pg_sleep(2)").query().listOfRows();
                return mark(jdbc, FIRST, FENCED_VALUE);
            }));
            outer.setRollbackOnly();
        }));

        assertThat(result.get()).as(EXPECTED_CUT_OFF).isEqualTo(new Fenced.CutOff<>(Fenced.Reason.COMMIT_REFUSED));
        assertThat(outerFailure).as("the outer transaction, untouched by the change").isNull();
        assertThat(detail(FIRST)).isNull();
    }

    // ---------------------------------------------------------------- small helpers

    /** Marks the row's detail 'other' on the given connection, in its open transaction, so it holds the row lock. */
    private static void markOther(final Connection connection, final UUID hearing) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE bulk_resulting_hearing SET failure_detail = 'other' WHERE hearing_id = ?")) {
            statement.setObject(1, hearing);
            statement.executeUpdate();
        }
    }

    /** The row's detail read on a connection of its own, outside any transaction of this thread. */
    private static String detailOutside(final UUID hearing) {
        try (Connection own = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement statement = own.prepareStatement(
                     "SELECT failure_detail FROM bulk_resulting_hearing WHERE hearing_id = ?")) {
            statement.setObject(1, hearing);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        } catch (final SQLException failed) {
            throw new IllegalStateException(failed);
        }
    }

    private static int raise(final JdbcClient jdbc, final String sqlState) {
        jdbc.sql("DO $$ BEGIN RAISE EXCEPTION 'synthetic' USING ERRCODE = '" + sqlState + "'; END $$").update();
        return 0;
    }

    /** Waits until some session waits on a lock (the other connection, blocked on this change's row). */
    private static void awaitLockWait(final JdbcClient jdbc) {
        final long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (jdbc.sql("SELECT count(*) FROM pg_locks WHERE NOT granted").query(Long.class).single() == 0) {
            if (System.nanoTime() - until > 0) {
                throw new IllegalStateException("no session came to wait on a lock");
            }
            sleep(20);
        }
    }

    private static void await(final CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch not released");
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static void sleep(final long millis) {
        try {
            TimeUnit.MILLISECONDS.sleep(millis);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}

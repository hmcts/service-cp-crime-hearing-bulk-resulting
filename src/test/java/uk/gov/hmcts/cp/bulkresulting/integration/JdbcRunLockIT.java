package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.scheduling.JdbcRunLock;

/**
 * Reconcile's lease on the database clock (006 FR-005, FR-010; US6 scenarios 1 and 2; plan.md, Run,
 * lock and fence): one statement acquires {@code bulk-reconcile} and returns the lease; racing runners
 * get exactly one; a live lease is never taken, a lapsed one is; release keeps the least hold and
 * matches the lease's identity, so a stale runner's release leaves its successor's lease; and the
 * instance clock is never read. No Spring context: one schema migrated by Flyway from V1. Every fixture
 * is synthetic.
 */
@Testcontainers
class JdbcRunLockIT {

    private static final String SCHEMA = "run_lock";
    private static final String NAME = "bulk-reconcile";
    private static final Duration MOST = Duration.ofMinutes(4);
    private static final Duration LEAST = Duration.ofSeconds(30);
    private static final Duration MARGIN = Duration.ofSeconds(30);
    private static final String LOCK_UNTIL = "lock_until";
    private static final String LOCKED_AT = "locked_at";
    private static final String LOCKED_BY = "locked_by";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static DataSource dataSource;
    private static JdbcClient client;

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(SCHEMA).locations("classpath:db/migration").load().migrate();
        final String url = POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + SCHEMA;
        dataSource = new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
        client = JdbcClient.create(dataSource);
    }

    @BeforeEach
    void empty() {
        client.sql("DELETE FROM bulk_job_lock").update();
    }

    private static JdbcRunLock lock(final String host) {
        return lock(host, LEAST);
    }

    private static JdbcRunLock lock(final String host, final Duration least) {
        return new JdbcRunLock(JdbcClient.create(dataSource), MOST, least, MARGIN, host, System::nanoTime);
    }

    /** A lock whose monotonic clock reads ten minutes ahead. */
    private static JdbcRunLock skewed(final String host) {
        return new JdbcRunLock(JdbcClient.create(dataSource), MOST, LEAST, MARGIN, host,
                () -> System.nanoTime() + Duration.ofMinutes(10).toNanos());
    }

    private static Map<String, Object> row() {
        return client.sql("SELECT lock_until, locked_at, locked_by FROM bulk_job_lock WHERE name = :n")
                .param("n", NAME).query().singleRow();
    }

    private static Instant instant(final Object value) {
        return ((Timestamp) value).toInstant();
    }

    private static Instant databaseNow() {
        return client.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
    }

    @Test
    @DisplayName("A host longer than 200 characters is cut to 200 in locked_by")
    void a_long_host_should_be_cut_to_two_hundred_characters() {
        final String host = "h".repeat(250);

        final RunLease lease = lock(host).acquire().orElseThrow(() -> new AssertionError("expected a lease"));

        assertThat(lease.lockedBy()).isEqualTo(row().get(LOCKED_BY)).matches("h{200}/[0-9a-f-]{36}");
    }

    @Test
    @DisplayName("One statement acquires bulk-reconcile and returns the lease as it was written")
    void acquire_should_return_the_lease_as_written_on_the_database_clock() {
        final Instant before = databaseNow();

        final Optional<RunLease> acquired = lock("pod-a").acquire();

        assertThat(acquired).as("expected exactly one lease, got 0").isPresent();
        final RunLease lease = acquired.orElseThrow();
        final Map<String, Object> row = row();
        assertThat(lease.lockedAt()).isEqualTo(instant(row.get(LOCKED_AT))).isAfterOrEqualTo(before)
                .isBeforeOrEqualTo(databaseNow());
        assertThat(lease.lockUntil()).isEqualTo(instant(row.get(LOCK_UNTIL))).isEqualTo(lease.lockedAt().plus(MOST));
        assertThat(lease.lockedBy()).isEqualTo(row.get(LOCKED_BY)).matches("pod-a/[0-9a-f-]{36}");
        assertThat(lease.cutoff()).isEqualTo(lease.lockUntil().minus(MARGIN));
        assertThat(lease.runMargin()).isEqualTo(MARGIN);
    }

    @Test
    @DisplayName("Three runners racing (latch): exactly one lease")
    void three_runners_racing_should_get_exactly_one_lease() throws Exception {
        final CountDownLatch start = new CountDownLatch(1);
        final List<Future<Optional<RunLease>>> races = new ArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(3)) {
            for (final String host : List.of("pod-a", "pod-b", "pod-c")) {
                final JdbcRunLock runner = lock(host);
                races.add(executor.submit(() -> {
                    start.await();
                    return runner.acquire();
                }));
            }
            start.countDown();
            final List<RunLease> leases = new ArrayList<>();
            for (final Future<Optional<RunLease>> race : races) {
                race.get(30, TimeUnit.SECONDS).ifPresent(leases::add);
            }
            assertThat(leases).as("expected exactly one lease").hasSize(1);
            assertThat(leases.getFirst().lockedBy()).isEqualTo(row().get(LOCKED_BY));
        }
    }

    @Test
    @DisplayName("A second acquire before lock_until gets none; after it lapses (moved back by SQL) it acquires")
    void a_live_lease_should_not_be_taken_and_a_lapsed_one_should() {
        final RunLease first = lock("pod-a").acquire().orElseThrow(() -> new AssertionError("expected a lease, got 0"));

        assertThat(lock("pod-b").acquire()).as("a live lease taken").isEmpty();
        assertThat(row().get(LOCKED_BY)).isEqualTo(first.lockedBy());

        client.sql("UPDATE bulk_job_lock SET lock_until = clock_timestamp() - interval '1 second'").update();

        final Optional<RunLease> second = lock("pod-b").acquire();
        assertThat(second).as("expected the lapsed lease taken").isPresent();
        assertThat(second.orElseThrow().lockedBy()).startsWith("pod-b/").isEqualTo(row().get(LOCKED_BY));
        assertThat(second.orElseThrow().lockedAt()).isAfter(first.lockedAt());
    }

    @Test
    @DisplayName("Release keeps the least hold: lock_until = locked_at + lockAtLeastFor")
    void release_soon_after_acquiring_should_keep_the_least_hold() {
        final JdbcRunLock runner = lock("pod-a");
        final RunLease lease = runner.acquire().orElseThrow(() -> new AssertionError("expected a lease, got 0"));

        runner.release(lease);

        final Map<String, Object> row = row();
        assertThat(instant(row.get(LOCK_UNTIL))).as("lock_until after release")
                .isEqualTo(lease.lockedAt().plus(LEAST));
        assertThat(instant(row.get(LOCKED_AT))).isEqualTo(lease.lockedAt());
        assertThat(row.get(LOCKED_BY)).isEqualTo(lease.lockedBy());
        assertThat(lock("pod-b").acquire()).as("held for its least hold").isEmpty();
    }

    @Test
    @DisplayName("Release after the least hold has passed: lock_until = the database's clock_timestamp()")
    void release_after_the_least_hold_should_end_the_lease_at_the_database_clock() throws InterruptedException {
        final JdbcRunLock runner = lock("pod-a", Duration.ofMillis(1));
        final RunLease lease = runner.acquire().orElseThrow(() -> new AssertionError("expected a lease, got 0"));
        Thread.sleep(200);
        final Instant before = databaseNow();

        runner.release(lease);

        final Instant until = instant(row().get(LOCK_UNTIL));
        assertThat(until).as("lock_until after release").isAfterOrEqualTo(before).isBeforeOrEqualTo(databaseNow());
        assertThat(lock("pod-b").acquire()).as("expected the released lease taken").isPresent();
    }

    @Test
    @DisplayName("The same owner with lock_until changed (by SQL): its release changes nothing")
    void a_release_whose_lease_end_was_changed_should_change_nothing() {
        final JdbcRunLock runner = lock("pod-a");
        final RunLease lease = runner.acquire().orElseThrow(() -> new AssertionError("expected a lease, got 0"));
        client.sql("UPDATE bulk_job_lock SET lock_until = lock_until + interval '1 minute'").update();
        final Instant changed = instant(row().get(LOCK_UNTIL));

        runner.release(lease);

        final Map<String, Object> row = row();
        assertThat(instant(row.get(LOCK_UNTIL))).as("lock_until after the release").isEqualTo(changed);
        assertThat(row.get(LOCKED_BY)).isEqualTo(lease.lockedBy());
        assertThat(instant(row.get(LOCKED_AT))).isEqualTo(lease.lockedAt());
    }

    @Test
    @DisplayName("A stale runner's release after a successor acquired changes nothing")
    void a_stale_release_should_leave_the_successors_lease() {
        final JdbcRunLock stale = lock("pod-a");
        final RunLease old = stale.acquire().orElseThrow(() -> new AssertionError("expected a lease, got 0"));
        client.sql("UPDATE bulk_job_lock SET lock_until = clock_timestamp() - interval '1 second'").update();
        final RunLease successor = lock("pod-b").acquire()
                .orElseThrow(() -> new AssertionError("expected the successor's lease, got 0"));

        stale.release(old);

        final Map<String, Object> row = row();
        assertThat(row.get(LOCKED_BY)).isEqualTo(successor.lockedBy());
        assertThat(instant(row.get(LOCKED_AT))).isEqualTo(successor.lockedAt());
        assertThat(instant(row.get(LOCK_UNTIL))).isEqualTo(successor.lockUntil());
    }

    @Test
    @DisplayName("A monotonic time ten minutes ahead changes no answer: the lease is judged on the database clock")
    void a_monotonic_time_ten_minutes_ahead_should_change_no_answer() {
        final Clock ahead = Clock.offset(Clock.systemUTC(), Duration.ofMinutes(10));
        client.sql("""
                        INSERT INTO bulk_job_lock (name, lock_until, locked_at, locked_by)
                        VALUES (:n, clock_timestamp() + interval '1 minute', clock_timestamp() - interval '3 minutes',
                                'pod-z/synthetic')""").param("n", NAME).update();

        assertThat(skewed("pod-a").acquire()).as("a lease live on the database clock, lapsed ten minutes on")
                .isEmpty();

        client.sql("UPDATE bulk_job_lock SET lock_until = clock_timestamp() - interval '1 second'").update();
        final RunLease lease = skewed("pod-a").acquire()
                .orElseThrow(() -> new AssertionError("expected exactly one lease, got 0"));
        assertThat(lease.lockedAt()).as("locked_at from the database clock")
                .isBeforeOrEqualTo(databaseNow())
                .isBefore(ahead.instant().minus(Duration.ofMinutes(9)));
        assertThat(lease.lockUntil()).isEqualTo(lease.lockedAt().plus(MOST));
    }

    @Test
    @DisplayName("The monotonic time a lease carries is read before the acquiring statement, so its cutoff errs early")
    void the_monotonic_time_should_be_read_before_the_acquiring_statement() {
        final long before = 1_000L;
        final long after = 2_000_000_000L;
        // Answers "after" once the acquiring statement has committed its lease (autocommit), "before" until then.
        final JdbcRunLock lock = new JdbcRunLock(JdbcClient.create(dataSource), MOST, LEAST, MARGIN, "pod-a",
                () -> client.sql("SELECT count(*) FROM bulk_job_lock WHERE name = :n AND lock_until > clock_timestamp()")
                        .param("n", NAME).query(Long.class).single() == 0L ? before : after);

        final RunLease lease = lock.acquire().orElseThrow(() -> new AssertionError("expected a lease"));

        assertThat(lease.acquiredNanos()).as("the monotonic time read before the statement").isEqualTo(before);
    }
}

package uk.gov.hmcts.cp.bulkresulting.scheduling;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLock;

/**
 * Reconcile's lease over {@code bulk_job_lock}, row {@code bulk-reconcile} (006 plan.md, Run, lock and
 * fence; data-model.md, Lease row). Acquired in one statement that returns the lease: an upsert that
 * takes the row only where its {@code lock_until} has passed on the database clock, setting
 * {@code locked_at = clock_timestamp()}, {@code lock_until = locked_at + lockAtMostFor} and
 * {@code locked_by = <host>/<runId>} (a new run id each time). The update part is evaluated after any
 * wait on the row's lock, so a successor that waited on a change holding the row {@code FOR SHARE}
 * starts only after that change ended. Released by an update matching all four columns of the lease,
 * so a stale runner whose lease was taken over changes nothing. The instance clock is never read.
 */
public class JdbcRunLock implements RunLock {

    /** The lease row's name. */
    public static final String NAME = RunLease.NAME;
    private static final int LOCKED_BY_HOST_MAX = 200;

    private final JdbcClient jdbcClient;
    private final Duration lockAtMostFor;
    private final Duration lockAtLeastFor;
    private final Duration runMargin;
    private final String host;
    private final LongSupplier nanoTime;

    /**
     * Creates the lock.
     *
     * @param jdbcClient     the JDBC client
     * @param lockAtMostFor  how long a lease holds
     * @param lockAtLeastFor the least a lease is held once released
     * @param runMargin      the cutoff's distance before the lease ends
     * @param host           this instance's name, the first part of {@code locked_by}
     * @param nanoTime       the monotonic clock
     */
    public JdbcRunLock(final JdbcClient jdbcClient, final Duration lockAtMostFor, final Duration lockAtLeastFor,
                       final Duration runMargin, final String host, final LongSupplier nanoTime) {
        this.jdbcClient = jdbcClient;
        this.lockAtMostFor = lockAtMostFor;
        this.lockAtLeastFor = lockAtLeastFor;
        this.runMargin = runMargin;
        this.host = host.length() > LOCKED_BY_HOST_MAX ? host.substring(0, LOCKED_BY_HOST_MAX) : host;
        this.nanoTime = nanoTime;
    }

    @Override
    public Optional<RunLease> acquire() {
        final String lockedBy = host + "/" + UUID.randomUUID();
        // Read before the statement, so the monotonic cutoff is never later than the database's: it errs early.
        final long acquiredNanos = nanoTime.getAsLong();
        return jdbcClient.sql("""
                        INSERT INTO bulk_job_lock (name, lock_until, locked_at, locked_by)
                        SELECT :name, t.now + :mostMillis * interval '1 millisecond', t.now, :by
                        FROM (SELECT clock_timestamp() AS now) t
                        ON CONFLICT (name) DO UPDATE
                            SET (locked_at, lock_until, locked_by) =
                                (SELECT n.now, n.now + :mostMillis * interval '1 millisecond', :by
                                 FROM (SELECT clock_timestamp() AS now) n)
                            WHERE bulk_job_lock.lock_until <= clock_timestamp()
                        RETURNING locked_at, lock_until, locked_by""")
                .param("name", NAME)
                .param("mostMillis", lockAtMostFor.toMillis())
                .param("by", lockedBy)
                .query((rs, rowNum) -> new RunLease(rs.getObject("locked_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("lock_until", OffsetDateTime.class).toInstant(), rs.getString("locked_by"),
                        runMargin, acquiredNanos))
                .optional();
    }

    @Override
    public void release(final RunLease lease) {
        jdbcClient.sql("""
                        UPDATE bulk_job_lock
                        SET lock_until = GREATEST(locked_at + :leastMillis * interval '1 millisecond', clock_timestamp())
                        WHERE name = :name AND locked_by = :by AND locked_at = :at AND lock_until = :until""")
                .param("leastMillis", lockAtLeastFor.toMillis())
                .param("name", NAME)
                .param("by", lease.lockedBy())
                .param("at", OffsetDateTime.ofInstant(lease.lockedAt(), ZoneOffset.UTC))
                .param("until", OffsetDateTime.ofInstant(lease.lockUntil(), ZoneOffset.UTC))
                .update();
    }
}

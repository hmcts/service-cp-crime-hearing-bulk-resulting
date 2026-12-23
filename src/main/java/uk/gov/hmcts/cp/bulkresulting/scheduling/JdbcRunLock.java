package uk.gov.hmcts.cp.bulkresulting.scheduling;

import java.time.Duration;
import java.util.Optional;
import java.util.function.LongSupplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLock;

/**
 * Reconcile's lease over {@code bulk_job_lock}, row {@code bulk-reconcile} (006 plan.md, Run, lock and
 * fence).
 */
public class JdbcRunLock implements RunLock {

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
        this.host = host;
        this.nanoTime = nanoTime;
    }

    @Override
    public Optional<RunLease> acquire() {
        return Optional.empty();
    }

    @Override
    public void release(final RunLease lease) {
        // Seam: released in T011.
    }
}

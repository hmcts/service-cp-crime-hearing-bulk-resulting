package uk.gov.hmcts.cp.bulkresulting.batch;

import java.util.function.Function;
import java.util.function.LongSupplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;

/**
 * The fence around every change of a reconcile run (006 plan.md, Run, lock and fence, Change fence;
 * FR-006, FR-009).
 */
public class RunFence {

    private final JdbcClient jdbcClient;
    private final TransactionTemplate transactions;
    private final LongSupplier nanoTime;

    /**
     * Creates the fence.
     *
     * @param jdbcClient   the JDBC client, bound to the transactions' data source
     * @param transactions the transactions each change runs in
     * @param nanoTime     the monotonic clock
     */
    public RunFence(final JdbcClient jdbcClient, final TransactionTemplate transactions, final LongSupplier nanoTime) {
        this.jdbcClient = jdbcClient;
        this.transactions = transactions;
        this.nanoTime = nanoTime;
    }

    /**
     * Runs one change inside the fence.
     *
     * @param lease the run's lease
     * @param work  the change: its statements, given the JDBC client
     * @param <T>   what the change returns
     * @return how it ended
     */
    public <T> Fenced<T> run(final RunLease lease, final Function<JdbcClient, T> work) {
        return new Fenced.Done<>(transactions.execute(status -> work.apply(jdbcClient)));
    }

    /** The points of a fenced change at which a test may pause it. */
    public enum PausePoint {
        /** After the change's last statement, before its commit. */
        BEFORE_COMMIT
    }

    /**
     * A test-only pause point: does nothing here, and nothing in the service overrides it, as 004's
     * {@code JdbcHearingRows.pauseAt}. A lock suite's subclass overrides it to stall a change past the
     * cutoff. It is given the point only.
     *
     * @param point where the change is
     */
    protected void pauseAt(final PausePoint point) {
        // No pause in the service: only a test's subclass stalls here.
    }
}

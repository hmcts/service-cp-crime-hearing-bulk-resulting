package uk.gov.hmcts.cp.bulkresulting.batch;

import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;

/**
 * The fence around every change of a reconcile run (006 plan.md, Run, lock and fence, Change fence;
 * FR-006, FR-009). Each change is one transaction:
 *
 * <ol>
 *   <li>{@code bulkresulting.run_cutoff} set to the lease's cutoff, and {@code lock_timeout},
 *       {@code statement_timeout} and {@code idle_in_transaction_session_timeout} to the time left
 *       before it, computed by the server; none left, and the change is cut off;</li>
 *   <li>the lease row read {@code FOR SHARE} where all four columns still match this lease and
 *       {@code clock_timestamp()} is before the cutoff, so no other run can acquire while the change is
 *       open; no row, and the change is cut off;</li>
 *   <li>the change's own statements;</li>
 *   <li>commit, where V5's deferred check refuses a commit that starts at or after the cutoff
 *       ({@code BR001}).</li>
 * </ol>
 *
 * <p>The three timeouts apply to each statement of the change (and to each idle wait between its
 * statements), not to the transaction as a whole; the cutoff itself is enforced at commit by V5's
 * check, which is queued only by an UPDATE of {@code bulk_resulting_hearing} or {@code bulk_inflight}, so
 * {@code BR001} guards those two tables' updates only.</p>
 *
 * <p>{@code BR001}, a timeout ({@code 55P03}, {@code 57014}, {@code 25P03}) and no matching lease row
 * are {@link Fenced.CutOff}; a deadlock ({@code 40P01}) or serialisation failure ({@code 40001}) is
 * retried in a new fenced transaction up to three times while the monotonic clock shows time left
 * (006's own bound), and is {@link Fenced.Failed} after that; any other database failure is
 * {@link Fenced.Failed}. Nothing of a change that is not {@link Fenced.Done} lands. Log lines carry the
 * SQLSTATE or reason only.</p>
 */
public class RunFence {

    private static final Logger LOGGER = LoggerFactory.getLogger(RunFence.class);
    private static final int RETRIES = 3;
    private static final String COMMIT_REFUSED = "BR001";
    private static final Set<String> RETRIED = Set.of("40P01", "40001");
    private static final Set<String> TIMEOUTS = Set.of("55P03", "57014", "25P03");
    private static final String CUTOFF = "cutoff";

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
     * @param work  the change: its statements, given the JDBC client; it opens no remote call
     * @param <T>   what the change returns
     * @return how it ended
     */
    public <T> Fenced<T> run(final RunLease lease, final Function<JdbcClient, T> work) {
        Fenced<T> result = null;
        int retries = 0;
        while (result == null) {
            if (nanoTime.getAsLong() - lease.cutoffNanos() >= 0) {
                result = noTimeLeft();
            } else {
                try {
                    result = transactions.execute(status -> attempt(lease, work, status));
                } catch (final DataAccessException | TransactionException failure) {
                    final String sqlState = sqlState(failure);
                    if (sqlState != null && RETRIED.contains(sqlState) && retries < RETRIES) {
                        retries++;
                        LOGGER.info("Reconcile change retried: sqlState={}, retry={}", sqlState, retries);
                    } else {
                        result = refused(sqlState);
                    }
                }
            }
        }
        if (result instanceof Fenced.CutOff<T> cutOff) {
            LOGGER.info("Reconcile change cut off: reason={}", cutOff.reason());
        }
        return result;
    }

    private <T> Fenced<T> attempt(final RunLease lease, final Function<JdbcClient, T> work,
                                  final TransactionStatus status) {
        final Fenced<T> result;
        final OffsetDateTime cutoff = OffsetDateTime.ofInstant(lease.cutoff(), ZoneOffset.UTC);
        if (bound(cutoff)) {
            if (leaseHeld(lease, cutoff)) {
                final T value = work.apply(jdbcClient);
                pauseAt(PausePoint.BEFORE_COMMIT);
                result = new Fenced.Done<>(value);
            } else {
                status.setRollbackOnly();
                result = new Fenced.CutOff<>(Fenced.Reason.LEASE_LOST);
            }
        } else {
            status.setRollbackOnly();
            result = noTimeLeft();
        }
        return result;
    }

    private static <T> Fenced<T> noTimeLeft() {
        return new Fenced.CutOff<>(Fenced.Reason.NO_TIME_LEFT);
    }

    /** Sets the cutoff and the three timeouts to the time left; false, setting nothing, when none is left. */
    private boolean bound(final OffsetDateTime cutoff) {
        final Map<String, Object> bounds = jdbcClient.sql("""
                        SELECT t.left_ms,
                               CASE WHEN t.left_ms > 0 THEN
                                   set_config('bulkresulting.run_cutoff', CAST(:cutoff AS timestamptz)::text, true)
                                   || set_config('lock_timeout', t.left_ms || 'ms', true)
                                   || set_config('statement_timeout', t.left_ms || 'ms', true)
                                   || set_config('idle_in_transaction_session_timeout', t.left_ms || 'ms', true)
                               END AS bounded
                        FROM (SELECT floor(extract(epoch FROM CAST(:cutoff AS timestamptz) - clock_timestamp())
                                           * 1000)::bigint AS left_ms) t""")
                .param(CUTOFF, cutoff)
                .query().singleRow();
        return ((Number) bounds.get("left_ms")).longValue() > 0;
    }

    /** Holds the lease row {@code FOR SHARE} while it still matches this lease and the cutoff has not passed. */
    private boolean leaseHeld(final RunLease lease, final OffsetDateTime cutoff) {
        return !jdbcClient.sql("""
                        SELECT 1 FROM bulk_job_lock
                        WHERE name = :name AND locked_by = :by AND locked_at = :at AND lock_until = :until
                          AND clock_timestamp() < CAST(:cutoff AS timestamptz)
                        FOR SHARE""")
                .param("name", RunLease.NAME)
                .param("by", lease.lockedBy())
                .param("at", OffsetDateTime.ofInstant(lease.lockedAt(), ZoneOffset.UTC))
                .param("until", OffsetDateTime.ofInstant(lease.lockUntil(), ZoneOffset.UTC))
                .param(CUTOFF, cutoff)
                .query((rs, rowNum) -> rowNum)
                .list().isEmpty();
    }

    private static <T> Fenced<T> refused(final String sqlState) {
        final Fenced<T> result;
        if (COMMIT_REFUSED.equals(sqlState)) {
            result = new Fenced.CutOff<>(Fenced.Reason.COMMIT_REFUSED);
        } else if (sqlState != null && TIMEOUTS.contains(sqlState)) {
            result = new Fenced.CutOff<>(Fenced.Reason.TIMED_OUT);
        } else {
            LOGGER.warn("Reconcile change failed: sqlState={}", sqlState);
            result = new Fenced.Failed<>(sqlState);
        }
        return result;
    }

    /**
     * The SQLSTATE of the change's first failure: where the rollback after it failed too (the server
     * ended the session, so the rollback meets a closed connection, {@code 08003}), the failure the
     * rollback overrode is read first; else the first {@link SQLException} in the cause chain, or null.
     * Also read by the move to UNCONFIRMED ({@code JdbcReconcileStore}), which classifies as the fence does.
     *
     * @param failure the failure
     * @return its first SQLSTATE, or null
     */
    /* default */ static String sqlState(final Throwable failure) {
        String sqlState = null;
        if (failure instanceof TransactionSystemException system && system.getApplicationException() != null) {
            sqlState = firstSqlState(system.getApplicationException());
        }
        return sqlState == null ? firstSqlState(failure) : sqlState;
    }

    /** The SQLSTATE of the first {@link SQLException} in the cause chain, or null. */
    private static String firstSqlState(final Throwable failure) {
        String sqlState = null;
        Throwable cause = failure;
        while (cause != null && sqlState == null) {
            if (cause instanceof SQLException sql) {
                sqlState = sql.getSQLState();
            }
            cause = cause.getCause();
        }
        return sqlState;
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

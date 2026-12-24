package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Instant;
import java.util.UUID;

/**
 * Reconcile's observation hook (006 plan.md, Logging; 007 hook-calls.md). Every method has a no-op
 * default; 006's bean is {@link NoOpReconcileObserver} and 007 supplies its own. A call made inside a
 * change's transaction may still be rolled back; the bean acts on it only once committed. Arguments
 * are identifiers, bounded values and counts only.
 */
public interface ReconcileObserver {

    /**
     * Inside the give-up's transaction, after its compare-and-set.
     *
     * @param event the give-up
     */
    default void hearingGivenUp(final GiveUpEvent event) {
        // No-op by default.
    }

    /**
     * Inside the correction's transaction, after its compare-and-set.
     *
     * @param event the correction
     */
    default void giveUpCorrected(final CorrectionEvent event) {
        // No-op by default.
    }

    /**
     * Inside the expiry's transaction, after its compare-and-set.
     *
     * @param event the expiry
     */
    default void giveUpExpired(final ExpiryEvent event) {
        // No-op by default.
    }

    /**
     * Once at the end of each run, outside any transaction, with the fields 007's hook-calls.md names
     * (run id, {@code runResult}, start, end, counts by action).
     *
     * @param runId   the run's id (a new UUID per run, as in its {@code locked_by})
     * @param outcome how the run ended
     * @param start   when the run started
     * @param end     when the run ended
     * @param counts  what it did
     */
    default void runFinished(final UUID runId, final RunOutcome outcome, final Instant start, final Instant end,
                             final RunCounts counts) {
        // No-op by default.
    }
}

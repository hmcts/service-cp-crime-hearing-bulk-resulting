package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * The pipeline's telemetry hook (004 plan.md, Seams with 007; 007 hook-calls.md). Every method has a
 * no-op default; 004's bean is {@code NoOpPipelineObserver} and 007 supplies its own. A call made in
 * a transaction is made after the change it reports and before the commit; the bean acts on it only
 * once committed. Arguments are identifiers and bounded values only.
 */
public interface PipelineObserver {

    /**
     * In every claim transaction, once the row is claimed.
     *
     * @param bulkRef   the batch
     * @param hearingId the hearing
     * @param kind      first, resume or expired_retaken
     * @param slotHeld  whether the row already held its slot before this claim
     * @param claimedAt the claim's database time
     */
    default void claimed(final BulkRef bulkRef, final UUID hearingId, final ClaimKind kind, final boolean slotHeld,
                         final OffsetDateTime claimedAt) {
        // No-op by default.
    }

    /**
     * In every final-move transaction (the template pass and the permission sweep included), after
     * the row's compare-and-set.
     *
     * @param change the change
     */
    default void finalMove(final StatusChange change) {
        // No-op by default.
    }

    /**
     * Once 006's {@code UnconfirmedMove} has returned true (committed), outside its transaction.
     *
     * @param change the change
     */
    default void movedToUnconfirmed(final StatusChange change) {
        // No-op by default.
    }

    /**
     * In the roll-up's transaction, when a recompute changed the batch's roll-up.
     *
     * @param bulkRef             the batch
     * @param previousRollup      the roll-up before
     * @param newRollup           the roll-up after
     * @param countsByFinalStatus the batch's rows by every status that is not open
     * @param createdAt           the batch's creation time
     */
    default void batchRolledUp(final BulkRef bulkRef, final Rollup previousRollup, final Rollup newRollup,
                               final Map<String, Integer> countsByFinalStatus, final OffsetDateTime createdAt) {
        // No-op by default.
    }

    /**
     * After each worker run, outside any transaction.
     *
     * @param step     the run's step ({@code read}, {@code att}, {@code share}, …)
     * @param duration the run's duration
     */
    default void stepRunEnded(final String step, final Duration duration) {
        // No-op by default.
    }

    /**
     * When a send's result is uncertain.
     *
     * @param step the command's step
     */
    default void commandUncertain(final String step) {
        // No-op by default.
    }

    /** Once an attendance repeat's (b) has committed. */
    default void attendanceRepeated() {
        // No-op by default.
    }

    /** When a worker's compare-and-set finds the row changed, so its write is lost. */
    default void writeLost() {
        // No-op by default.
    }

    /**
     * After each poll that passed the gates.
     *
     * @param duration the poll's duration
     */
    default void pollEnded(final Duration duration) {
        // No-op by default.
    }

    /**
     * When the expired-wait rule takes the row (REPEAT or UNCONFIRM): its wait ended by the deadline.
     *
     * @param step   the command's step
     * @param waited the time since the step started, on the database clock at the claim
     */
    default void waitEndedByDeadline(final String step, final Duration waited) {
        // No-op by default.
    }
}

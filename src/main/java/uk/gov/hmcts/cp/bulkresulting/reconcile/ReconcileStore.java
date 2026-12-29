package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Instant;
import java.util.List;

/**
 * Reconcile's store (006 plan.md, One run; data-model.md). The candidate reads are read-only and made
 * outside the fence; every decision made from them is re-checked by the compare-and-set of the write
 * that acts on it. Writes are added story by story.
 */
public interface ReconcileStore {

    /**
     * Every UNCONFIRMED row, ordered by its give-up deadline {@code D} computed on the database clock,
     * then {@code bulk_id}, then {@code hearing_id}. Every time flag is the query's own database clock.
     *
     * @return the rows
     */
    List<UnconfirmedRow> unconfirmed();

    /**
     * Unverified NOT_SHARED give-ups last checked before the run started, least recently checked first.
     *
     * @param runStart the run's start
     * @param limit    the most rows
     * @return the rows
     */
    List<GiveUpCheckRow> giveUpChecks(Instant runStart, int limit);

    /**
     * How many NOT_SHARED give-ups are unverified.
     *
     * @return the count
     */
    int unverifiedCount();

    /**
     * Every taken in-flight slot, by slot number.
     *
     * @return the slots
     */
    List<TakenSlot> takenSlots();

    /**
     * Frees a slot no PENDING or IN_PROGRESS row records, in one fenced change that re-checks it under
     * the slot's lock (data-model.md, Orphaned slots; FR-023).
     *
     * @param lease the run's lease
     * @param slot  the slot as read
     * @return true when freed; false when the slot was re-taken or is recorded
     * @throws RunCutOffException when the fence cut the change off
     * @throws RunFailedException when the change failed
     */
    boolean freeOrphan(RunLease lease, TakenSlot slot);

    /**
     * Writes a settling decision for an UNCONFIRMED row (SUCCESS or SHARED_ELSEWHERE, CONFLICT or
     * NOT_ELIGIBLE) in one fenced change: the batch locked, then any slot the row holds, then the row's
     * compare-and-set, which re-checks the decision on the database clock, then the slot freed and the batch
     * rolled up (data-model.md, Statuses and codes written, Writes; FR-013, FR-014, FR-015).
     *
     * @param lease    the run's lease
     * @param row      the row as read
     * @param decision a {@link RowDecision.Settle}, {@link RowDecision.Conflict} or
     *                 {@link RowDecision.NotEligible}
     * @return true when written; false when the compare-and-set was lost (the row changed since it was read),
     *         nothing written
     * @throws RunCutOffException when the fence cut the change off
     * @throws RunFailedException when the change failed
     */
    boolean settle(RunLease lease, UnconfirmedRow row, RowDecision decision);
}

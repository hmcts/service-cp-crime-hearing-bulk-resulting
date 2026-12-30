package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Reconcile's store (006 plan.md, One run; data-model.md). The candidate reads are read-only and made
 * outside the fence; every decision made from them is re-checked by the compare-and-set of the write
 * that acts on it. Writes are added story by story. A write the observation hook is told of takes the
 * hook as an argument, so the store holds none and 004's move through it can make no hook call.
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
     * Unverified NOT_SHARED give-ups whose verification period has not ended, last checked before the run
     * started, least recently checked first. Ended ones are left out before the limit applies, so the limit is
     * spent on the queue {@link #checksNeeded} sizes; one that ended since the run's expiries were read is
     * expired by the next run.
     *
     * @param runStart the run's start
     * @param limit    the most rows
     * @return the rows
     */
    List<GiveUpCheckRow> giveUpChecks(Instant runStart, int limit);

    /**
     * Every unverified NOT_SHARED give-up whose verification period has ended
     * ({@code clock_timestamp() >= given_up_at + verificationPeriod}), oldest given up first.
     *
     * @return the rows
     */
    List<GiveUpCheckRow> expiredGiveUps();

    /**
     * How many checks a run must make so that every give-up not read yet is read within its verification
     * period (plan.md, Reserved checks; FR-021a). Over the unverified NOT_SHARED give-ups whose period has not
     * ended, in the order {@link #giveUpChecks} reads them, {@code k} is a give-up's place, counting every one
     * ahead of it, and its runs left are ⌊(given_up_at + verificationPeriod − now) ÷ longestBetweenRuns⌋, at
     * least 1, on the database clock. The answer is the largest ⌈k ÷ runs left⌉ over the give-ups not checked
     * since they were given up ({@code give_up_checked_at = given_up_at}).
     *
     * @param longestBetweenRuns the longest time from one run's start to the next's
     * @return the checks needed, 0 when every give-up has been read; the largest {@code int} at most
     */
    int checksNeeded(Duration longestBetweenRuns);

    /**
     * Every taken in-flight slot, by slot number.
     *
     * @return the slots
     */
    List<TakenSlot> takenSlots();

    /**
     * Frees a slot no PENDING or IN_PROGRESS row records, in one fenced change that re-checks it under
     * the slot's lock, taken without waiting (data-model.md, Orphaned slots; FR-023).
     *
     * @param lease the run's lease
     * @param slot  the slot as read
     * @return true when freed; false when the slot's lock is held by another session, or the slot was re-taken or
     *         is recorded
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

    /**
     * Gives an UNCONFIRMED row up at its deadline in one fenced change: the batch locked, then any slot the
     * row holds, then the row's compare-and-set, which re-checks the deadline on the database clock, then the
     * batch rolled up (data-model.md, Give-up; FR-019, FR-021). No draft-ownership record is written.
     *
     * @param lease    the run's lease
     * @param row      the row as read
     * @param decision the give-up
     * @param observer the hook, told of the give-up inside its transaction, after the compare-and-set
     * @return true when written; false when the compare-and-set was lost, nothing written
     * @throws RunCutOffException when the fence cut the change off
     * @throws RunFailedException when the change failed
     */
    boolean giveUp(RunLease lease, UnconfirmedRow row, RowDecision.GiveUp decision, ReconcileObserver observer);

    /**
     * Records a give-up check that changes no status: {@code give_up_checked_at}, and VERIFIED when the
     * check verified it, in one fenced change whose compare-and-set is on {@code row_version} and
     * {@code status = 'NOT_SHARED'}, so a late success wins (data-model.md, Give-up check states; FR-021a).
     *
     * @param lease    the run's lease
     * @param row      the give-up as read
     * @param decision the check's result: VERIFIED, or no state
     * @param observer the hook (no call: a check that changes no status is told to no one)
     * @return true when written; false when the compare-and-set was lost
     * @throws RunCutOffException when the fence cut the change off
     * @throws RunFailedException when the change failed
     */
    boolean recordCheck(RunLease lease, GiveUpCheckRow row, RowDecision.CheckOutcome decision, ReconcileObserver observer);

    /**
     * Corrects an unverified give-up a check found shared with this batch's lines to SUCCESS, in one fenced
     * change: the batch locked, then the row's compare-and-set on {@code row_version} and
     * {@code status = 'NOT_SHARED'}, then the batch rolled up again (FR-021a).
     *
     * @param lease    the run's lease
     * @param row      the give-up as read
     * @param decision the check's result: CORRECTED, with the sharer and shared time
     * @param observer the hook, told of the correction inside its transaction, after the compare-and-set
     * @return true when written; false when the compare-and-set was lost
     * @throws RunCutOffException when the fence cut the change off
     * @throws RunFailedException when the change failed
     */
    boolean correct(RunLease lease, GiveUpCheckRow row, RowDecision.CheckOutcome decision, ReconcileObserver observer);

    /**
     * Ends an unverified give-up whose verification period has ended, unread, as EXPIRED, in one fenced
     * change whose compare-and-set is on {@code row_version} and {@code status = 'NOT_SHARED'} (FR-021a;
     * US3 scenario 9).
     *
     * @param lease    the run's lease
     * @param row      the give-up as read
     * @param observer the hook, told of the expiry inside its transaction, after the compare-and-set
     * @return true when written; false when the compare-and-set was lost
     * @throws RunCutOffException when the fence cut the change off
     * @throws RunFailedException when the change failed
     */
    boolean expire(RunLease lease, GiveUpCheckRow row, ReconcileObserver observer);

    /**
     * Resumes a candidate at the step where it stopped, in one fenced change (data-model.md, Resume;
     * FR-016 to FR-018).
     *
     * @param lease    the run's lease
     * @param row      the row as read
     * @param decision the resume, with the step the row is set at
     * @return true when written; false when the compare-and-set was lost, nothing written
     * @throws RunCutOffException when the fence cut the change off
     * @throws RunFailedException when the change failed
     */
    boolean resume(RunLease lease, UnconfirmedRow row, RowDecision.Resume decision);

    /**
     * Sends a save-resend candidate back to READ for its save to be sent again, in one fenced change
     * (data-model.md, Save resend; FR-017a).
     *
     * @param lease the run's lease
     * @param row   the row as read
     * @return true when written; false when the compare-and-set was lost, nothing written
     * @throws RunCutOffException when the fence cut the change off
     * @throws RunFailedException when the change failed
     */
    boolean resendSave(RunLease lease, UnconfirmedRow row);
}

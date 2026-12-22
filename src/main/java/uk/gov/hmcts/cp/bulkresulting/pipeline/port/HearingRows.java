package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.DueBatch;
import uk.gov.hmcts.cp.bulkresulting.pipeline.FinalOutcome;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * The hearing rows, under the row contract. Every write after the claim is a compare-and-set on the
 * row version, fenced by the worker's claim token and processing deadline, and bumps the version;
 * a lost compare-and-set is an empty result or false, never an exception.
 */
public interface HearingRows {

    /**
     * Claims due rows this slice can advance, each with an in-flight slot (taken in the same
     * transaction when the row holds none), skipping locked rows, batches and slots. A PENDING row is
     * claimed only when its batch is admitted: the template pass has judged its template's links
     * intact (FR-026a), so a row of a batch judged broken, or not yet judged, is never claimed.
     *
     * @param owner    the worker instance
     * @param limit    the most rows to claim
     * @param admitted the batches whose PENDING rows may be claimed
     * @return the claimed rows
     */
    List<PipelineRow> claim(String owner, int limit, Set<UUID> admitted);

    /**
     * The template pass's list: the distinct batches with due PENDING rows that no live claim holds,
     * other than the batches the pass leaves out (those it has judged intact or found unreadable), in
     * the claim's order (oldest due first, then the earlier batch, then the bulkId). A batch judged
     * broken is listed again while it has such rows, so they are moved.
     *
     * @param limit   the most batches
     * @param skipped the batches left out
     * @return the batches
     */
    List<DueBatch> duePendingBatches(int limit, Set<UUID> skipped);

    /**
     * The batch's stored template, as far as its links are read: each line's id and child line ids,
     * in order.
     *
     * @param bulkId the batch
     * @return the lines, or empty when a stored line id or link is not a UUID string (a store fault:
     *         nothing is guessed)
     */
    Optional<List<TemplateLine>> storedTemplate(UUID bulkId);

    /**
     * The template pass's move (FR-026a; row contract, Template pass): in one transaction, the batch
     * locked {@code FOR UPDATE}, then its due PENDING rows with no live claim and no slot
     * ({@code FOR UPDATE SKIP LOCKED}), each moved by compare-and-set to TECHNICAL_FAILURE
     * (TEMPLATE_LINK) with no claim, no slot and no call, then the batch rolled up.
     *
     * @param bulkId the batch whose template's links are broken
     * @return the rows moved; a locked row, or one under a live claim, is left to the next pass
     */
    int failTemplateLink(UUID bulkId);

    /**
     * (b): records an attendance as sent before the call. When the id is new, {@code attempts} is 0
     * and {@code step_started_at} now.
     *
     * @param row           the claimed row
     * @param correlationId the id
     * @param defendantId   the defendant
     * @param eventWait     the deadline from now
     * @return the new version, or empty when the compare-and-set was lost
     */
    Optional<Integer> recordAttendanceSent(PipelineRow row, String correlationId, UUID defendantId,
                                           Duration eventWait);

    /**
     * (b): records the save as sent before the call: step DRAFT_SENT, the id current; when the id is
     * new, {@code attempts} is 0 and {@code step_started_at} now, unless a back-off of the save's
     * reference data read already set it (FR-035: the budget runs from the start of the step).
     *
     * @param row           the claimed row
     * @param correlationId the save's id
     * @param eventWait     the deadline from now
     * @return the new version, or empty when the compare-and-set was lost
     */
    Optional<Integer> recordSaveSent(PipelineRow row, String correlationId, Duration eventWait);

    /**
     * (b): records the share as sent before the call: step SHARE_SENT, the id current and added to
     * {@code share_correlation_ids} if absent; when the id is new, {@code attempts} is 0 and
     * {@code step_started_at} now.
     *
     * @param row           the claimed row
     * @param correlationId the share's id
     * @param eventWait     the deadline from now
     * @return the new version, or empty when the compare-and-set was lost
     */
    Optional<Integer> recordShareSent(PipelineRow row, String correlationId, Duration eventWait);

    /**
     * (b) for 006's REPEAT: sets the repeat marker to the current id and a new deadline.
     *
     * @param row       the claimed row
     * @param eventWait the deadline from now
     * @return the new version, or empty when lost
     */
    Optional<Integer> recordRepeatSent(PipelineRow row, Duration eventWait);

    /**
     * The pre-send check: the claim, version and deadline still hold, with a whole call's time (connect
     * + read timeout) plus the write reserve left before the deadline, and a retry's budget is not spent.
     *
     * @param row        the claimed row
     * @param version    the version (b) wrote
     * @param retry      whether this send is a retry
     * @param timeLeftNeeded the time that must be left before the deadline: a whole call plus the write reserve
     * @return whether the command may be sent
     */
    boolean mayStillSend(PipelineRow row, int version, boolean retry, Duration timeLeftNeeded);

    /**
     * Releases the claim after an accepted or uncertain call, the row unchanged otherwise.
     *
     * @param row     the claimed row
     * @param version the version (b) wrote
     * @return false when lost
     */
    boolean release(PipelineRow row, int version);

    /**
     * Releases the claim, due again after a delay, the row unchanged otherwise (WAIT, or a step not
     * built in this slice).
     *
     * @param row   the claimed row
     * @param delay due after it
     * @return false when lost
     */
    boolean waitAgain(PipelineRow row, Duration delay);

    /**
     * Takes back a command shown not sent: the claim-time step, defendant and marker restored, the
     * id and {@code step_started_at} kept, {@code attempts} + 1, the cause recorded, due after the
     * back-off capped at the budget's end.
     *
     * @param row     the claimed row, as read at claim
     * @param version the version (b) wrote
     * @param delay   the back-off
     * @param budget  the step's budget
     * @param detail  the bounded cause
     * @return false when lost
     */
    boolean rollBackNotSent(PipelineRow row, int version, Duration delay, Duration budget, String detail);

    /**
     * Moves the row to a final status other than SUCCESS, releasing its slot and rolling the batch up
     * (FR-012, FR-014). A status with no failure code (DRAFT_IN_PROGRESS) clears the failure detail
     * (FR-042). SUCCESS goes through {@link #finishSuccess}, with who shared the day and when.
     *
     * @param row     the claimed row
     * @param version the version held
     * @param outcome the status and code; never SUCCESS (refused with {@link IllegalArgumentException})
     * @param detail  the bounded detail, or null to keep the recorded one
     * @return false when lost
     */
    boolean finish(PipelineRow row, int version, FinalOutcome outcome, String detail);

    /**
     * Records the read (row-contract.md, "Read recorded"): step READ, the version read and the ids
     * read; {@code attempts} 0 and {@code step_started_at} cleared, as the save is a new step; failure
     * detail cleared; due now; claim released; slot kept.
     *
     * @param row         the claimed row
     * @param versionRead the version read, L
     * @param targets     the ids read
     * @return false when lost
     */
    boolean recordRead(PipelineRow row, int versionRead, ReadTargets targets);

    /**
     * Backs off a query that may pass later (row-contract.md, "Back-off"): {@code attempts} + 1, the
     * cause recorded, due after the delay capped at the step's budget end, claim released, slot kept;
     * the re-check pass recorded in {@code recheck_passed_at} when it has passed. A back-off from a row
     * with no budget running (the save's reference data read at READ, whose read ended the read's
     * budget) starts one: {@code step_started_at} is set when NULL.
     *
     * @param row           the claimed row
     * @param delay         the back-off
     * @param budget        the step's budget
     * @param detail        the bounded cause
     * @param recheckPassed whether the access re-check has passed
     * @return false when lost
     */
    boolean backOff(PipelineRow row, Duration delay, Duration budget, String detail, boolean recheckPassed);

    /**
     * Moves the row to SHARED_ELSEWHERE with the sharer and the shared date (start of that day,
     * Europe/London), as {@link #finish} does otherwise (FR-020).
     *
     * @param row      the claimed row
     * @param version  the version held
     * @param sharedBy the sharer, or null
     * @param sharedOn the shared date, or null
     * @return false when lost
     */
    boolean finishShared(PipelineRow row, int version, UUID sharedBy, LocalDate sharedOn);

    /**
     * Moves the row to SUCCESS with the batch's submitter as who shared it, read from the batch in the
     * same compare-and-set, and the shared date (start of that day, Europe/London), as {@link #finish}
     * does otherwise (FR-020).
     *
     * @param row      the claimed row
     * @param version  the version held
     * @param sharedOn the latest shared date of this batch's own lines
     * @return false when lost
     */
    boolean finishSuccess(PipelineRow row, int version, LocalDate sharedOn);

    /**
     * The permission sweep (FR-018b; plan.md, Permission withdrawn): in one transaction, the batch
     * locked, the initiating row validated under its lock, then it and every PENDING or IN_PROGRESS row
     * of the batch not yet past its re-check, claimed or not, moved to NOT_ELIGIBLE
     * (PERMISSION_WITHDRAWN), their slots freed and the batch rolled up. Rows past the re-check carry
     * on. When the initiating row's claim, version, status, step or deadline no longer holds, nothing is
     * written.
     *
     * @param row    the claimed row whose re-check found the permission gone
     * @param detail the bounded detail
     * @return the rows moved, the initiating row included; 0 when lost
     */
    int withdrawPermission(PipelineRow row, String detail);
}

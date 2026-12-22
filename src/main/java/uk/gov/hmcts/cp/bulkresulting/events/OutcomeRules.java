package uk.gov.hmcts.cp.bulkresulting.events;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId.CommandStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;

/**
 * The rule order for a kept event (005 data-model): the receipt checks, the attendance rules, the share
 * success and late success (rule 7), a share's STATE "207" (rule 8: judged first with no read, then
 * with the day's shared results, {@link SharedReadOutcome}), the save confirmation with bulk's draft
 * ownership (rule 9) and the rejection rows of the outcome table ({@link RejectionMapping}). Pure.
 *
 * <p>Every rule of the data model's rule order and every row of the outcome table is built: no kept
 * event waits for a rule any more. {@link #RULE_NOT_BUILT} stays only as the historic reason of events
 * stored before these rules, which the sweep judges again under them.</p>
 */
public final class OutcomeRules {

    /** Rule 1. */
    public static final String MALFORMED_PAYLOAD = "MALFORMED_PAYLOAD";
    /** Rule 2. */
    public static final String PAYLOAD_MISMATCH = "PAYLOAD_MISMATCH";
    /** Rule 3. */
    public static final String NOT_AN_ANSWER = "NOT_AN_ANSWER";
    /** Rules 4 and 10, final row. */
    public static final String ROW_FINAL = "ROW_FINAL";
    /** Rules 4 and 10, parked row. */
    public static final String ROW_PARKED = "ROW_PARKED";
    /** Rules 5 and 12. */
    public static final String ROW_MOVED_ON = "ROW_MOVED_ON";
    /** Rule 5, a try 004 rolled back. */
    public static final String COMMAND_NOT_SENT = "COMMAND_NOT_SENT";
    /** Rule 7, a share success on a row already SUCCESS. */
    public static final String ALREADY_RECORDED = "ALREADY_RECORDED";
    /** Rule 6. */
    public static final String AWAITING_COMMAND = "AWAITING_COMMAND";
    /**
     * Historic: the reason events waited with before their rules were built. No rule produces it now;
     * events already stored with it are judged again by the sweep under the rules built since.
     */
    public static final String RULE_NOT_BUILT = "RULE_NOT_BUILT";

    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final String SUCCESS = "SUCCESS";
    private static final String UNCONFIRMED = "UNCONFIRMED";
    /** The park a save refused for a version conflict leaves (outcome table, VERSION "101" / "102"). */
    private static final String CONFLICT_PENDING = "CONFLICT_PENDING";
    /** Rule 9: no ownership record is written for a row whose day is shared. */
    private static final List<String> SHARED = List.of(SUCCESS, "SHARED_ELSEWHERE");
    /** The steps that show the attempt's save confirmed. */
    private static final List<Step> PAST_THE_SAVE = List.of(Step.DRAFT_SAVED, Step.ATTENDANCE_SENT, Step.SHARE_SENT);

    private OutcomeRules() {
    }

    /**
     * Rules 1 and 2, decided at receipt from the fields as received.
     *
     * @param name    the event
     * @param id      the correlation id
     * @param payload the fields
     * @return the ERROR reason, or empty when the event passes both
     */
    public static Optional<String> receiptCheck(final OutcomeEventName name, final CorrelationId id,
                                                final PayloadFields payload) {
        Optional<String> error = Optional.empty();
        if (payload.malformed() || missingRequired(name, payload)) {
            error = Optional.of(MALFORMED_PAYLOAD);
        } else if (differs(payload.hearingId(), id.hearingId()) || differs(payload.hearingDay(), id.hearingDay())
                || id.defendantId() != null && differs(payload.defendantId(), id.defendantId())) {
            error = Optional.of(PAYLOAD_MISMATCH);
        }
        return error;
    }

    private static boolean missingRequired(final OutcomeEventName name, final PayloadFields payload) {
        return switch (name) {
            case HEARING_RESULTED_SUCCESS -> false;
            case DEFENDANT_ATTENDANCE_UPDATED -> payload.hearingId() == null || payload.defendantId() == null;
            case MANAGE_RESULTS_FAILED -> payload.hearingId() == null || payload.errorType() == null
                    || payload.errorCode() == null;
            case DRAFT_RESULT_SAVED, SHARE_RESULTS_FAILED, RESULTS_VALIDATION_FAILED -> payload.hearingId() == null;
        };
    }

    private static boolean differs(final Object inPayload, final Object inId) {
        return inPayload != null && !inPayload.equals(inId);
    }

    /**
     * Rules 3 onwards, against the row as the applying transaction found it.
     *
     * @param event the kept event
     * @param row   the row
     * @return the decision
     */
    public static Decision judge(final KeptEvent event, final HearingRowState row) {
        return judge(event, row, Optional.empty());
    }

    private static Decision judge(final KeptEvent event, final HearingRowState row,
                                  final Optional<QueryResult<List<ShareLine>>> answer) {
        final CorrelationId id = event.correlationId();
        final Decision decision;
        if (event.name().answers(id.step())) {
            decision = switch (id.step()) {
                case ATTENDANCE -> judgeAttendance(id, row);
                case SAVE -> event.name() == OutcomeEventName.DRAFT_RESULT_SAVED ? judgeSave(id, row)
                        : judgeRejection(event, row, saveRecordedAsSent(id, row), waitingOnSave(id, row), answer);
                case SHARE -> judgeShare(event, row, answer);
            };
        } else {
            decision = new Decision.NoChange(NOT_AN_ANSWER);
        }
        return decision;
    }

    /**
     * Rules 3 onwards with the STATE "207" read's answer judged in (rule 8), against the row as the
     * recording transaction found it.
     *
     * @param event  the kept event
     * @param row    the row
     * @param answer hearing's {@code get-share-result-v2} answer, as the submitter
     * @return the decision
     */
    public static Decision judgeWithSharedRead(final KeptEvent event, final HearingRowState row,
                                               final QueryResult<List<ShareLine>> answer) {
        return judge(event, row, Optional.of(answer));
    }

    /**
     * A share's answer: a success by rule 7, a rejection by the outcome table. A share is recorded as sent
     * exactly when its id is in {@code share_correlation_ids}, in any attempt.
     */
    private static Decision judgeShare(final KeptEvent event, final HearingRowState row,
                                       final Optional<QueryResult<List<ShareLine>>> answer) {
        final CorrelationId id = event.correlationId();
        final boolean recorded = row.shareCorrelationIds().contains(id.value());
        final Decision decision;
        if (event.name() == OutcomeEventName.HEARING_RESULTED_SUCCESS) {
            decision = recorded ? recordedSuccess(row) : notRecorded(id, row);
        } else {
            decision = judgeRejection(event, row, recorded, waitingOnShare(id, row), answer);
        }
        return decision;
    }

    /**
     * Rule 7 (FR-016): a success for a recorded share makes the row SUCCESS whatever its status, its
     * failure cleared ("a late success always wins"), unless it is SUCCESS already. On an IN_PROGRESS row
     * it is the hearing's final change; on any other row it is a late success.
     */
    private static Decision recordedSuccess(final HearingRowState row) {
        final Decision decision;
        if (SUCCESS.equals(row.status())) {
            decision = new Decision.NoChange(ALREADY_RECORDED);
        } else if (IN_PROGRESS.equals(row.status())) {
            decision = new Decision.Settle(row.rowVersion(), SUCCESS, null, null, null, null);
        } else {
            decision = new Decision.LateSuccess(row.rowVersion());
        }
        return decision;
    }

    /**
     * A rejection: rules 4 to 6 when its command is not recorded as sent; a share's STATE "207" by rule 8;
     * otherwise rule 10 (final or parked: no change), rule 11 (the row waiting on it: the outcome table) or
     * rule 12 (moved on).
     */
    private static Decision judgeRejection(final KeptEvent event, final HearingRowState row, final boolean recorded,
                                           final boolean waiting,
                                           final Optional<QueryResult<List<ShareLine>>> answer) {
        final RejectionMapping.Outcome outcome = RejectionMapping.map(event.name(), event.correlationId(),
                event.payload().errorType(), event.payload().errorCode());
        final Decision decision;
        if (recorded && outcome instanceof RejectionMapping.AllTargetsShared) {
            decision = allTargetsShared(event, row, answer);
        } else if (recorded) {
            decision = recordedRejection(outcome, row, waiting);
        } else {
            decision = notRecorded(event.correlationId(), row);
        }
        return decision;
    }

    /**
     * Rule 8 (FR-018): a STATE "207" for a share the row recorded as sent, in any attempt. A final row, or
     * one parked ALL_TARGETS_SHARED_PENDING, is left with no read; any other (IN_PROGRESS in the share's
     * attempt or a later one, an expired wait, a CONFLICT_PENDING park) needs the day's shared results,
     * then is settled or parked by them.
     */
    private static Decision allTargetsShared(final KeptEvent event, final HearingRowState row,
                                             final Optional<QueryResult<List<ShareLine>>> answer) {
        final Decision decision;
        if (row.isFinal()) {
            decision = new Decision.NoChange(ROW_FINAL);
        } else if (row.isParked() && SharedReadOutcome.ALL_TARGETS_SHARED_PENDING.equals(row.failureCode())) {
            decision = new Decision.NoChange(ROW_PARKED);
        } else {
            decision = answer.map(read -> SharedReadOutcome.decide(event, row, read))
                    .orElseGet(() -> new Decision.NeedsSharedRead(row.rowVersion()));
        }
        return decision;
    }

    /** Rules 10 to 12 for a rejection whose command is recorded as sent. */
    private static Decision recordedRejection(final RejectionMapping.Outcome outcome, final HearingRowState row,
                                              final boolean waiting) {
        final Decision decision;
        if (row.isFinal() || row.isParked()) {
            decision = new Decision.NoChange(row.isFinal() ? ROW_FINAL : ROW_PARKED);
        } else if (waiting && outcome instanceof RejectionMapping.Settle settle) {
            decision = new Decision.Settle(row.rowVersion(), settle.status(), settle.failureCode(), settle.detail(),
                    settle.errorType(), settle.errorCode());
        } else if (waiting && outcome instanceof RejectionMapping.Park park) {
            decision = new Decision.Park(row.rowVersion(), park.failureCode(), park.detail());
        } else {
            decision = new Decision.NoChange(ROW_MOVED_ON);
        }
        return decision;
    }

    /** Rule 11 for a share: the row waiting on this share as the current command. */
    private static boolean waitingOnShare(final CorrelationId id, final HearingRowState row) {
        return waitingStatus(row) && row.step() == Step.SHARE_SENT && id.value().equals(row.commandCorrelationId());
    }

    /**
     * A draft-saved: rules 4 to 6 when the save is not recorded as sent; otherwise rule 9 (ownership
     * unless the row is SUCCESS or SHARED_ELSEWHERE), then rules 10 to 12.
     */
    private static Decision judgeSave(final CorrelationId id, final HearingRowState row) {
        final Decision decision;
        if (saveRecordedAsSent(id, row) && id.attempt() < row.attempt()) {
            decision = earlierAttemptsSave(id, row);
        } else if (saveRecordedAsSent(id, row)) {
            decision = recordedSave(id, row);
        } else {
            decision = notRecorded(id, row);
        }
        return decision;
    }

    /**
     * Rule 9 for an earlier attempt's save, answered once the row is in a later attempt. A resumed attempt
     * never reads the draft again, so {@code version_read} + 1 still names the version that save wrote,
     * and the draft-saved is judged as the current attempt's would be: ownership unless the row is SUCCESS
     * or SHARED_ELSEWHERE. A row still at its own resent save is confirmed and goes on to attendance (see
     * {@link #atItsResentSave}); otherwise rules 10 and 12 record ownership with no row change, a park
     * on anything but the resent save's version conflict staying parked.
     */
    private static Decision earlierAttemptsSave(final CorrelationId id, final HearingRowState row) {
        final Decision decision;
        if (SHARED.contains(row.status())) {
            decision = new Decision.NoChange(ROW_FINAL);
        } else if (atItsResentSave(id, row)) {
            decision = new Decision.ConfirmSave(row.rowVersion(), versionWritten(row));
        } else if (row.isFinal() || row.isParked()) {
            decision = new Decision.RecordOwnership(row.isFinal() ? ROW_FINAL : ROW_PARKED, row.rowVersion(),
                    versionWritten(row));
        } else {
            decision = new Decision.RecordOwnership(ROW_MOVED_ON, row.rowVersion(), versionWritten(row));
        }
        return decision;
    }

    /** Rule 9, then rules 10 to 12, for a save recorded as sent. */
    private static Decision recordedSave(final CorrelationId id, final HearingRowState row) {
        final Decision decision;
        if (SHARED.contains(row.status())) {
            decision = new Decision.NoChange(ROW_FINAL);
        } else if (row.isFinal() || row.isParked()) {
            decision = new Decision.RecordOwnership(row.isFinal() ? ROW_FINAL : ROW_PARKED, row.rowVersion(),
                    versionWritten(row));
        } else if (waitingOnSave(id, row)) {
            decision = new Decision.ConfirmSave(row.rowVersion(), versionWritten(row));
        } else {
            // Rule 12. An open row recording the save is IN_PROGRESS or UNCONFIRMED: 004's "Read recorded"
            // makes a row IN_PROGRESS before any save is sent, so no PENDING row is at DRAFT_SENT.
            decision = new Decision.RecordOwnership(ROW_MOVED_ON, row.rowVersion(), versionWritten(row));
        }
        return decision;
    }

    /**
     * 004's send boundary for a save: the current command at DRAFT_SENT whatever the status; confirmed
     * earlier in its attempt; or attempt 1's save once the row is in a later attempt. 006 resumes a row
     * at most once, so a later attempt is attempt 2 and its only earlier attempt is 1, which always sent
     * its save (004 starts every row at READ and the resume follows a sent step).
     */
    private static boolean saveRecordedAsSent(final CorrelationId id, final HearingRowState row) {
        final boolean current = id.value().equals(row.commandCorrelationId()) && row.step() == Step.DRAFT_SENT;
        final boolean confirmed = id.attempt() == row.attempt() && pastTheSave(row);
        final boolean earlierAttempt = id.attempt() == 1 && row.attempt() > 1;
        return current || confirmed || earlierAttempt;
    }

    /**
     * The row is at its own resent save, which an earlier attempt's confirmed save settles: stepped back
     * to READ for the resend and not yet sent (IN_PROGRESS, or an expired wait), sent at DRAFT_SENT under
     * this attempt's save id and waiting, or parked CONFLICT_PENDING there because hearing refused that
     * resend (VERSION 101 or 102) once the earlier save had landed. A park on any other command stays.
     */
    private static boolean atItsResentSave(final CorrelationId id, final HearingRowState row) {
        final boolean resentSave = row.step() == Step.DRAFT_SENT
                && new CorrelationId(id.bulkId(), id.hearingId(), id.hearingDay(), row.attempt(), CommandStep.SAVE, null)
                .value().equals(row.commandCorrelationId());
        return row.step() == Step.READ && waitingStatus(row)
                || resentSave && (waitingStatus(row) || row.isParked() && CONFLICT_PENDING.equals(row.failureCode()));
    }

    /** The attempt's save confirmed; a null step (claimed, not yet read) is not past it. */
    private static boolean pastTheSave(final HearingRowState row) {
        return row.step() != null && PAST_THE_SAVE.contains(row.step());
    }

    /** Rule 11 for a save. */
    private static boolean waitingOnSave(final CorrelationId id, final HearingRowState row) {
        return waitingStatus(row) && row.step() == Step.DRAFT_SENT && id.value().equals(row.commandCorrelationId());
    }

    /** The draft version bulk's save wrote: the version read, plus one (data-model, bulk_draft_owner). */
    private static int versionWritten(final HearingRowState row) {
        if (row.versionRead() == null) {
            throw new IllegalStateException("A row recording a save has no draft version read");
        }
        return row.versionRead() + 1;
    }

    /** IN_PROGRESS, or UNCONFIRMED with no park code (an expired wait, FR-017). */
    private static boolean waitingStatus(final HearingRowState row) {
        return IN_PROGRESS.equals(row.status()) || UNCONFIRMED.equals(row.status()) && row.failureCode() == null;
    }

    private static Decision judgeAttendance(final CorrelationId id, final HearingRowState row) {
        final Decision decision;
        if (notReadDefendant(id, row)) {
            // Rule 3: bulk sends attendance only for a defendant it read, so this answers none of its commands.
            decision = new Decision.NoChange(NOT_AN_ANSWER);
        } else if (recordedAsSent(id, row) && (row.isFinal() || row.isParked())) {
            decision = new Decision.NoChange(row.isFinal() ? ROW_FINAL : ROW_PARKED);
        } else if (recordedAsSent(id, row)) {
            decision = waitingOn(id, row) ? new Decision.ConfirmAttendance(id.defendantId(), row.rowVersion())
                    : new Decision.NoChange(ROW_MOVED_ON);
        } else {
            decision = notRecorded(id, row);
        }
        return decision;
    }

    /** The row has been read and the answer's defendant is not among the defendants read. */
    private static boolean notReadDefendant(final CorrelationId id, final HearingRowState row) {
        return row.readTargets() != null && !row.readTargets().distinctDefendantIds().contains(id.defendantId());
    }

    /** 004's send boundary for an attendance: the current command at its sent step, or confirmed in this attempt. */
    private static boolean recordedAsSent(final CorrelationId id, final HearingRowState row) {
        final String value = id.value();
        final boolean current = value.equals(row.commandCorrelationId()) && row.step() == Step.ATTENDANCE_SENT
                && Objects.equals(row.pendingDefendantId(), id.defendantId());
        final boolean repeated = value.equals(row.repeatUsedCorrelationId());
        final boolean confirmed = id.attempt() == row.attempt() && row.confirmedDefendantIds().contains(id.defendantId());
        return current || repeated || confirmed;
    }

    private static Decision notRecorded(final CorrelationId id, final HearingRowState row) {
        final Decision decision;
        if (row.isFinal() || row.isParked()) {
            decision = new Decision.NoChange(row.isFinal() ? ROW_FINAL : ROW_PARKED);
        } else if (id.value().equals(row.commandCorrelationId())) {
            decision = new Decision.NoChange(COMMAND_NOT_SENT);
        } else if (movedPast(id, row)) {
            decision = new Decision.NoChange(ROW_MOVED_ON);
        } else {
            decision = new Decision.Wait(AWAITING_COMMAND);
        }
        return decision;
    }

    /**
     * Whether the row is past this command, not recorded as sent: an earlier attempt, or in this attempt
     * at the share or, for an attendance, at a defendant later in the order read. A save not recorded as
     * sent is in its attempt only before its (b), so only an earlier attempt is past it; a share is the
     * attempt's last command, so no defendant's attendance is past it.
     */
    private static boolean movedPast(final CorrelationId id, final HearingRowState row) {
        final boolean moved;
        if (id.attempt() < row.attempt()) {
            moved = true;
        } else if (id.attempt() > row.attempt()) {
            moved = false;
        } else if (row.step() == Step.SHARE_SENT) {
            moved = true;
        } else if (id.step() == CommandStep.ATTENDANCE && row.step() == Step.ATTENDANCE_SENT
                && row.readTargets() != null) {
            final List<UUID> order = row.readTargets().distinctDefendantIds();
            final UUID current = row.pendingDefendantId() == null ? lastConfirmed(row) : row.pendingDefendantId();
            final int currentAt = current == null ? -1 : order.indexOf(current);
            final int answerAt = order.indexOf(id.defendantId());
            moved = currentAt >= 0 && answerAt >= 0 && currentAt > answerAt;
        } else {
            moved = false;
        }
        return moved;
    }

    private static UUID lastConfirmed(final HearingRowState row) {
        final List<UUID> confirmed = row.confirmedDefendantIds();
        return confirmed.isEmpty() ? null : confirmed.getLast();
    }

    /** Rule 11 for an attendance. */
    private static boolean waitingOn(final CorrelationId id, final HearingRowState row) {
        return waitingStatus(row) && row.step() == Step.ATTENDANCE_SENT && Objects.equals(row.pendingDefendantId(), id.defendantId())
                && id.value().equals(row.commandCorrelationId());
    }
}

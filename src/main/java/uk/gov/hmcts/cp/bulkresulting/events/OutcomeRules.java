package uk.gov.hmcts.cp.bulkresulting.events;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId.CommandStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;

/** The rule order for a kept event (005 data-model), as far as this slice builds it. Pure. */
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
    /** Rule 6. */
    public static final String AWAITING_COMMAND = "AWAITING_COMMAND";
    /** A save or share event: its rules are not built in this slice. */
    public static final String RULE_NOT_BUILT = "RULE_NOT_BUILT";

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
        final CorrelationId id = event.correlationId();
        final Decision decision;
        if (event.name().answers(id.step())) {
            decision = id.step() == CommandStep.ATTENDANCE ? judgeAttendance(id, row)
                    : new Decision.Wait(RULE_NOT_BUILT);
        } else {
            decision = new Decision.NoChange(NOT_AN_ANSWER);
        }
        return decision;
    }

    private static Decision judgeAttendance(final CorrelationId id, final HearingRowState row) {
        final Decision decision;
        if (recordedAsSent(id, row) && (row.isFinal() || row.isParked())) {
            decision = new Decision.NoChange(row.isFinal() ? ROW_FINAL : ROW_PARKED);
        } else if (recordedAsSent(id, row)) {
            decision = waitingOn(id, row) ? new Decision.ConfirmAttendance(id.defendantId(), row.rowVersion())
                    : new Decision.NoChange(ROW_MOVED_ON);
        } else {
            decision = notRecorded(id, row);
        }
        return decision;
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
     * Whether the row is past this attendance: an earlier attempt, or in this attempt at the share or
     * at a defendant later in the order read.
     */
    private static boolean movedPast(final CorrelationId id, final HearingRowState row) {
        final boolean moved;
        if (id.attempt() < row.attempt()) {
            moved = true;
        } else if (id.attempt() > row.attempt()) {
            moved = false;
        } else if (row.step() == Step.SHARE_SENT) {
            moved = true;
        } else if (row.step() == Step.ATTENDANCE_SENT && row.readTargets() != null) {
            final List<UUID> order = row.readTargets().distinctDefendantIds();
            final UUID current = row.pendingDefendantId() == null ? lastConfirmed(row) : row.pendingDefendantId();
            moved = current != null && order.indexOf(current) > order.indexOf(id.defendantId());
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
        final boolean status = "IN_PROGRESS".equals(row.status()) || "UNCONFIRMED".equals(row.status())
                && row.failureCode() == null;
        return status && row.step() == Step.ATTENDANCE_SENT && Objects.equals(row.pendingDefendantId(), id.defendantId())
                && id.value().equals(row.commandCorrelationId());
    }
}

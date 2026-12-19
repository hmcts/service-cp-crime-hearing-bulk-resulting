package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.util.List;
import java.util.UUID;

/**
 * Decides a claimed row's next action from its recorded state alone (FR-038): never from a 2xx, a
 * read or elapsed time. Pure.
 */
public final class StepPlanner {

    private StepPlanner() {
    }

    /**
     * The next action.
     *
     * <ul>
     *     <li>No step: the read (FR-022).</li>
     *     <li>READ: the save, at the version read plus one (FR-025, FR-027).</li>
     *     <li>DRAFT_SAVED, or ATTENDANCE_SENT with no defendant awaited: the first defendant read, in
     *     order, whose attendance is not confirmed in this attempt (FR-029); with none left, the
     *     share.</li>
     *     <li>DRAFT_SENT, ATTENDANCE_SENT with a defendant awaited, or SHARE_SENT: the command is
     *     recorded as sent and the row came due at its deadline with no outcome, so the expired-wait rule
     *     decides. No attendance is sent before the save is confirmed (DRAFT_SAVED).</li>
     * </ul>
     *
     * @param row the claimed row
     * @return the action
     */
    public static NextAction plan(final PipelineRow row) {
        return row.step() == null ? new NextAction.Read() : switch (row.step()) {
            case READ -> new NextAction.Save();
            case DRAFT_SAVED -> nextDefendant(row);
            case ATTENDANCE_SENT -> row.pendingDefendantId() == null ? nextDefendant(row) : new NextAction.AwaitOutcome();
            case DRAFT_SENT, SHARE_SENT -> new NextAction.AwaitOutcome();
        };
    }

    private static NextAction nextDefendant(final PipelineRow row) {
        final List<UUID> confirmed = row.confirmedDefendantIds();
        return row.readTargets().distinctDefendantIds().stream()
                .filter(defendant -> !confirmed.contains(defendant))
                .findFirst()
                .<NextAction>map(NextAction.SendAttendance::new)
                .orElseGet(NextAction.Share::new);
    }
}

package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import uk.gov.hmcts.cp.bulkresulting.pipeline.AttendanceCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CallResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SaveCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SendWindow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareCommand;

/** Hearing's commands, as the submitter. Each returns the call's result and classifies nothing else. */
public interface HearingCommands {

    /**
     * Sends one defendant's attendance.
     *
     * @param command the command
     * @param window  the send window, started just before the command's (b) committed; past it, no
     *                body byte is sent and the result is not sent (FR-034a)
     * @return the call's result
     */
    CallResult attendance(AttendanceCommand command, SendWindow window);

    /**
     * Sends the share of one hearing day.
     *
     * @param command the command
     * @param window  the send window, started just before the share's (b) committed; past it, no body
     *                byte is sent and the result is not sent (FR-034a)
     * @return the call's result
     */
    CallResult share(ShareCommand command, SendWindow window);

    /**
     * Sends the save of one hearing day's draft.
     *
     * @param command the command
     * @param window  the send window, started just before the save's (b) committed; past it, no body
     *                byte is sent and the result is not sent (FR-034a)
     * @return the call's result
     */
    CallResult save(SaveCommand command, SendWindow window);
}

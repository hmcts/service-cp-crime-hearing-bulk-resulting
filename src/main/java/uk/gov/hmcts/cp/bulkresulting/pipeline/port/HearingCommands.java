package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import uk.gov.hmcts.cp.bulkresulting.pipeline.AttendanceCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CallResult;

/** Hearing's commands, as the submitter. Each returns the call's result and classifies nothing else. */
public interface HearingCommands {

    /**
     * Sends one defendant's attendance.
     *
     * @param command the command
     * @return the call's result
     */
    CallResult attendance(AttendanceCommand command);
}

package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.util.UUID;

/** What a run does next for a row, decided from its recorded state alone (FR-038). */
public sealed interface NextAction permits NextAction.Read, NextAction.Save, NextAction.SendAttendance,
        NextAction.Share, NextAction.AwaitOutcome, NextAction.NotBuilt {

    /** The row has not been read: the read step (FR-022). */
    record Read() implements NextAction {
    }

    /** The row has been read: the save at the version read plus one (FR-025, FR-027). */
    record Save() implements NextAction {
    }

    /**
     * Send the batch's attendance for this defendant (FR-029).
     *
     * @param defendantId the defendant
     */
    record SendAttendance(UUID defendantId) implements NextAction {
    }

    /** Every defendant's attendance is confirmed in this attempt: the share is next (FR-031). */
    record Share() implements NextAction {
    }

    /** A command is recorded as sent and its deadline has passed with no outcome (FR-033). */
    record AwaitOutcome() implements NextAction {
    }

    /** The row's step needs a step not built yet (the save, FR-025). */
    record NotBuilt() implements NextAction {
    }
}

package uk.gov.hmcts.cp.bulkresulting.events;

import java.util.UUID;

/** What applying a kept event does (005 data-model, Rule order). */
public sealed interface Decision permits Decision.Error, Decision.NoChange, Decision.Wait, Decision.ConfirmAttendance,
        Decision.ConfirmSave, Decision.RecordOwnership {

    /**
     * ERROR, final.
     *
     * @param reason the bounded reason
     */
    record Error(String reason) implements Decision {
    }

    /**
     * APPLIED with no row change.
     *
     * @param reason the bounded reason
     */
    record NoChange(String reason) implements Decision {
    }

    /**
     * Stays RECEIVED; judged again by the sweep. Not a failure.
     *
     * @param reason the bounded reason
     */
    record Wait(String reason) implements Decision {
    }

    /**
     * The attendance for this defendant is confirmed (outcome table, att).
     *
     * @param defendantId the defendant
     * @param rowVersion  the version judged
     */
    record ConfirmAttendance(UUID defendantId, int rowVersion) implements Decision {
    }

    /**
     * The save is confirmed (outcome table, save; 004's row contract, "Save confirmed"), and bulk's
     * ownership of the draft is recorded in the same change (rule 9, FR-014).
     *
     * @param rowVersion     the version judged
     * @param versionWritten the draft version the save wrote: the row's {@code version_read} + 1
     */
    record ConfirmSave(int rowVersion, int versionWritten) implements Decision {
    }

    /**
     * APPLIED with no row change, but bulk's ownership of the draft its save wrote is recorded (rule 9,
     * then rule 10 or 12: FR-014).
     *
     * @param reason         the bounded reason the row is not changed
     * @param rowVersion     the version judged; the record is written only while the row is still at it
     * @param versionWritten the draft version the save wrote: the row's {@code version_read} + 1
     */
    record RecordOwnership(String reason, int rowVersion, int versionWritten) implements Decision {
    }
}

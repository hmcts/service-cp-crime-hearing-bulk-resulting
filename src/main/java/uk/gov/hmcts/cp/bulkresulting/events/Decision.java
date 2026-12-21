package uk.gov.hmcts.cp.bulkresulting.events;

import java.util.UUID;

/** What applying a kept event does (005 data-model, Rule order). */
public sealed interface Decision permits Decision.Error, Decision.NoChange, Decision.Wait, Decision.ConfirmAttendance,
        Decision.ConfirmSave, Decision.RecordOwnership, Decision.Settle, Decision.Park, Decision.LateSuccess {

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

    /**
     * A rejection moves the row to a final status (outcome table, rule 11; FR-012, FR-022, FR-023), or a
     * share success moves an IN_PROGRESS row to SUCCESS with no failure (rule 7, FR-016): the slot freed
     * and the batch rolled up in the same change.
     *
     * @param rowVersion    the version judged
     * @param status        the final status
     * @param failureCode   the failure code, or null for SUCCESS
     * @param failureDetail the bounded detail (data-model, {@code failure_detail}), or null for SUCCESS
     * @param errorType     hearing's error type, only for a pair the outcome table maps, or null
     * @param errorCode     hearing's error code, only for a pair the outcome table maps, or null
     */
    record Settle(int rowVersion, String status, String failureCode, String failureDetail, String errorType,
                  String errorCode) implements Decision {
    }

    /**
     * A rejection parks the row UNCONFIRMED with a park code, keeping its step (FR-015, FR-022): the slot
     * freed, the row neither claimed nor due, its first and last UNCONFIRMED times recorded.
     *
     * @param rowVersion    the version judged
     * @param failureCode   the park code
     * @param failureDetail the bounded detail (data-model, {@code failure_detail})
     */
    record Park(int rowVersion, String failureCode, String failureDetail) implements Decision {
    }

    /**
     * A share success for a share the row records as sent, on a row that is not IN_PROGRESS: an
     * UNCONFIRMED row (an expired wait or a park), or a final status other than SUCCESS (rule 7, FR-016:
     * "a late success always wins"). The row becomes SUCCESS with its failure cleared, the slot freed if
     * held and the batch rolled up again whatever its status (FR-023).
     *
     * @param rowVersion the version judged
     */
    record LateSuccess(int rowVersion) implements Decision {
    }
}

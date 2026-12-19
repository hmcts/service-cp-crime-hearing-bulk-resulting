package uk.gov.hmcts.cp.bulkresulting.events;

import java.util.UUID;

/** What applying a kept event does (005 data-model, Rule order). */
public sealed interface Decision permits Decision.Error, Decision.NoChange, Decision.Wait, Decision.ConfirmAttendance {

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
}

package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Instant;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;

/**
 * What reconcile decides for one row from its reads (006 data-model.md, Settling, Resume, Save resend,
 * Give-up and Give-up check states). Each variant is written by its story's change, a compare-and-set
 * that re-checks the decision; until then a variant is left for the next run.
 */
public sealed interface RowDecision permits RowDecision.Unchanged, RowDecision.Settle, RowDecision.Conflict,
        RowDecision.NotEligible, RowDecision.Resume, RowDecision.SaveResend, RowDecision.GiveUp,
        RowDecision.CheckOutcome {

    /** Nothing changes on this run. */
    record Unchanged() implements RowDecision {
    }

    /**
     * Settled as shared: SUCCESS or SHARED_ELSEWHERE (FR-013 (a), (b)).
     *
     * @param status   the status written: SUCCESS or SHARED_ELSEWHERE
     * @param sharedBy the sharer recorded, or null
     * @param sharedAt the shared time recorded, or null
     */
    record Settle(ReconcileStatus status, UUID sharedBy, Instant sharedAt) implements RowDecision {

        /**
         * Refuses a status a settle as shared may not write.
         *
         * @param status   the status written
         * @param sharedBy the sharer recorded, or null
         * @param sharedAt the shared time recorded, or null
         * @throws IllegalArgumentException when the status is neither SUCCESS nor SHARED_ELSEWHERE
         */
        public Settle {
            if (status != ReconcileStatus.SUCCESS && status != ReconcileStatus.SHARED_ELSEWHERE) {
                throw new IllegalArgumentException("A settle as shared writes SUCCESS or SHARED_ELSEWHERE, not "
                        + status);
            }
        }
    }

    /** A CONFLICT_PENDING park settled as CONFLICT (FR-013 (c)). */
    record Conflict() implements RowDecision {
    }

    /**
     * A refused read: NOT_ELIGIBLE (FR-012).
     *
     * @param failureCode the failure code written: NOT_PERMITTED
     */
    record NotEligible(ReconcileFailureCode failureCode) implements RowDecision {

        /**
         * Refuses a failure code NOT_ELIGIBLE may not carry.
         *
         * @param failureCode the failure code written
         * @throws IllegalArgumentException when the code is not NOT_PERMITTED
         */
        public NotEligible {
            if (failureCode != ReconcileFailureCode.NOT_PERMITTED) {
                throw new IllegalArgumentException("NOT_ELIGIBLE carries NOT_PERMITTED, not " + failureCode);
            }
        }
    }

    /**
     * Resumed at the step where it stopped (FR-016, FR-017).
     *
     * @param step the step the resumed row is set at
     */
    record Resume(Step step) implements RowDecision {

        /**
         * Refuses a step a resume may not set.
         *
         * @param step the step the resumed row is set at
         * @throws IllegalArgumentException when the step is neither ATTENDANCE_SENT nor DRAFT_SAVED
         */
        public Resume {
            if (step != Step.ATTENDANCE_SENT && step != Step.DRAFT_SAVED) {
                throw new IllegalArgumentException("A resume sets ATTENDANCE_SENT or DRAFT_SAVED, not " + step);
            }
        }
    }

    /** Sent back to READ for its save to be sent again (FR-017a). */
    record SaveResend() implements RowDecision {
    }

    /**
     * Given up at its deadline (FR-019).
     *
     * @param status      the status written
     * @param failureCode the failure code written
     * @param check       the give-up check state written, or null for none
     */
    record GiveUp(ReconcileStatus status, ReconcileFailureCode failureCode, GiveUpCheck check) implements RowDecision {

        /**
         * Refuses a combination no give-up writes (data-model.md, Give-up).
         *
         * @param status      the status written
         * @param failureCode the failure code written
         * @param check       the give-up check state written, or null for none
         * @throws IllegalArgumentException when it is neither NOT_SHARED with OUTCOME_NOT_CONFIRMED, VERIFIED or
         *                                  UNVERIFIED, nor SHARED_ELSEWHERE with UNATTRIBUTED and no check
         */
        public GiveUp {
            final boolean notShared = status == ReconcileStatus.NOT_SHARED
                    && failureCode == ReconcileFailureCode.OUTCOME_NOT_CONFIRMED
                    && (check == GiveUpCheck.VERIFIED || check == GiveUpCheck.UNVERIFIED);
            final boolean unattributed = status == ReconcileStatus.SHARED_ELSEWHERE
                    && failureCode == ReconcileFailureCode.UNATTRIBUTED && check == null;
            if (!notShared && !unattributed) {
                throw new IllegalArgumentException("A give-up writes NOT_SHARED (OUTCOME_NOT_CONFIRMED, VERIFIED or "
                        + "UNVERIFIED) or SHARED_ELSEWHERE (UNATTRIBUTED, no check), not " + status + " ("
                        + failureCode + ", " + check + ")");
            }
        }
    }

    /**
     * A give-up check's result (FR-021a).
     *
     * @param check    the give-up check state written, or null when only the check time is recorded
     * @param sharedBy the sharer recorded on a correction, or null
     * @param sharedAt the shared time recorded on a correction, or null
     */
    record CheckOutcome(GiveUpCheck check, UUID sharedBy, Instant sharedAt) implements RowDecision {

        /**
         * Refuses a combination no check writes (data-model.md, Give-up check states).
         *
         * @param check    the give-up check state written, or null when only the check time is recorded
         * @param sharedBy the sharer recorded on a correction, or null
         * @param sharedAt the shared time recorded on a correction, or null
         * @throws IllegalArgumentException when it is neither CORRECTED with a sharer and a shared time, nor
         *                                  VERIFIED or no state with neither
         */
        public CheckOutcome {
            final boolean corrected = check == GiveUpCheck.CORRECTED && sharedBy != null && sharedAt != null;
            final boolean notCorrected = (check == null || check == GiveUpCheck.VERIFIED) && sharedBy == null
                    && sharedAt == null;
            if (!corrected && !notCorrected) {
                throw new IllegalArgumentException("A check writes CORRECTED with a sharer and shared time, or VERIFIED "
                        + "or no state with neither, not " + check + " with sharer " + (sharedBy == null ? "absent"
                        : "given") + " and shared time " + (sharedAt == null ? "absent" : "given"));
            }
        }
    }
}

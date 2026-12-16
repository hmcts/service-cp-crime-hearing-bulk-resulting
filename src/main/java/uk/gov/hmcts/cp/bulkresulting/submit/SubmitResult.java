package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.List;
import java.util.UUID;

/** What a submit, or a replay of one, answers once the hearings have been taken or found held. */
public sealed interface SubmitResult permits SubmitResult.Accepted, SubmitResult.NoneTaken {

    /**
     * The batch.
     *
     * @return the {@code bulkId}
     */
    UUID bulkId();

    /**
     * At least one hearing was taken: 202 (FR-021).
     *
     * @param bulkId             the batch
     * @param takenCount         hearings taken
     * @param notTakenHearingIds hearings held by another batch, in ascending id order
     */
    record Accepted(UUID bulkId, int takenCount, List<UUID> notTakenHearingIds) implements SubmitResult {

        /**
         * Copies the list.
         *
         * @param bulkId             the batch
         * @param takenCount         hearings taken
         * @param notTakenHearingIds hearings not taken
         */
        public Accepted {
            notTakenHearingIds = List.copyOf(notTakenHearingIds);
        }
    }

    /**
     * Every hearing was held by another batch: the batch is REFUSED, 409 {@code NO_HEARINGS_TAKEN}
     * (FR-022).
     *
     * @param bulkId     the batch
     * @param hearingIds every requested hearing, in ascending id order
     */
    record NoneTaken(UUID bulkId, List<UUID> hearingIds) implements SubmitResult {

        /**
         * Copies the list.
         *
         * @param bulkId     the batch
         * @param hearingIds the hearings
         */
        public NoneTaken {
            hearingIds = List.copyOf(hearingIds);
        }
    }
}

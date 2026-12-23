package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.UUID;

/**
 * A batch already kept under a {@code bulkId}, as a replay needs it (FR-003).
 *
 * @param createdBy   the submitter
 * @param requestHash the fingerprint of the submission it was taken for
 * @param answer      the answer recorded at submit, rebuilt from the store
 * @param batchRef    the telemetry reference kept with the batch when its {@code bulkId} is withheld
 *                    (FR-033a), else null
 */
public record RecordedBatch(UUID createdBy, String requestHash, SubmitResult answer, UUID batchRef) {

    /**
     * A batch whose {@code bulkId} is not withheld.
     *
     * @param createdBy   the submitter
     * @param requestHash the fingerprint
     * @param answer      the recorded answer
     */
    public RecordedBatch(final UUID createdBy, final String requestHash, final SubmitResult answer) {
        this(createdBy, requestHash, answer, null);
    }
}

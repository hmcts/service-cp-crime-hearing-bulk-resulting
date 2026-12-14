package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.UUID;

/**
 * A batch already kept under a {@code bulkId}, as a replay needs it (FR-003).
 *
 * @param createdBy   the submitter
 * @param requestHash the fingerprint of the submission it was taken for
 * @param answer      the answer recorded at submit, rebuilt from the store
 */
public record RecordedBatch(UUID createdBy, String requestHash, SubmitResult answer) {
}

package uk.gov.hmcts.cp.bulkresulting.submit.port;

import java.util.Optional;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchStoreUnavailableException;
import uk.gov.hmcts.cp.bulkresulting.submit.NewBatch;
import uk.gov.hmcts.cp.bulkresulting.submit.RecordedBatch;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitResult;

/** The batch store's side of the submit: the replay read and the take (FR-003, FR-020 to FR-024). */
public interface BatchStore {

    /**
     * Reads a batch already kept under a {@code bulkId}.
     *
     * @param bulkId the batch id
     * @return the batch, or empty when none is kept
     * @throws BatchStoreUnavailableException when the store cannot be read
     */
    Optional<RecordedBatch> find(UUID bulkId);

    /**
     * Records the batch and one row per requested hearing in one transaction: PENDING and due at
     * once when taken, NOT_TAKEN naming the holding batch when the hearing is in flight elsewhere.
     *
     * @param batch what the batch records
     * @return the answer, or empty when a batch with this {@code bulkId} was committed first; after a
     *         commit that was not acknowledged, the answer read back for the batch this take kept, or
     *         empty when another submit's batch is kept under the {@code bulkId}
     * @throws BatchStoreUnavailableException when the store fails; nothing was written, except when the
     *         commit was not acknowledged and the read back found no batch or failed: the batch may then
     *         still be recorded, and a resend with the same {@code bulkId} settles it as a replay (003
     *         plan, Uncertain commit)
     */
    Optional<SubmitResult> take(NewBatch batch);
}

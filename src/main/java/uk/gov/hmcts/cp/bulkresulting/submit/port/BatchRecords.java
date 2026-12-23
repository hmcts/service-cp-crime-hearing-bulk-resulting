package uk.gov.hmcts.cp.bulkresulting.submit.port;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchStoreUnavailableException;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchSummaryView;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchView;

/** The batch store's support reads (003 FR-026 to FR-028): the store only, no Common Platform call. */
public interface BatchRecords {

    /**
     * Reads a batch and its rows, the rows by hearing id.
     *
     * @param bulkId the batch id
     * @return the batch, or empty when none is kept
     * @throws BatchStoreUnavailableException when the store cannot be read
     */
    Optional<BatchView> batch(UUID bulkId);

    /**
     * Reads the batches at a court centre created in the {@code days} × 24 hours before now, by the
     * database's clock, newest first, then by {@code bulkId}.
     *
     * @param courtCentreId the court centre
     * @param days          how many days back, 1 to 90
     * @return the batches
     * @throws BatchStoreUnavailableException when the store cannot be read
     */
    List<BatchSummaryView> atCourt(UUID courtCentreId, int days);
}

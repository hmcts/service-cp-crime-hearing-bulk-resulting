package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.List;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BatchRecords;

/**
 * The support reads (003 FR-026 to FR-028): {@code GET /batches/{bulkId}} and {@code GET /batches}.
 * They read the batch store only, make no Common Platform call and are not limited by the caller's
 * placements. Not built yet: the seam answers nothing.
 */
public class BatchReads {

    /** The days {@code GET /batches} looks back when none are given. */
    public static final int DEFAULT_DAYS = 30;

    private final BatchRecords records;

    /**
     * Creates the reads.
     *
     * @param records the batch store's reads
     */
    public BatchReads(final BatchRecords records) {
        this.records = records;
    }

    /**
     * A batch as recorded.
     *
     * @param bulkId the batch id
     * @return the batch
     * @throws BatchNotFoundException when none is kept under the id
     */
    public BatchView batch(final UUID bulkId) {
        return records.batch(bulkId).orElse(null);
    }

    /**
     * The batches at a court centre.
     *
     * @param courtCentreId the court centre
     * @param days          how many days back, 1 to 90; null for {@link #DEFAULT_DAYS}
     * @return the batches, newest first
     */
    public List<BatchSummaryView> atCourt(final UUID courtCentreId, final Integer days) {
        return List.of();
    }
}

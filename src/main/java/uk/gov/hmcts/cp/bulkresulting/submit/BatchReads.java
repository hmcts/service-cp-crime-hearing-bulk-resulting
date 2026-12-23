package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.List;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.search.InvalidFilterException;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BatchRecords;

/**
 * The support reads (003 FR-026 to FR-028): {@code GET /batches/{bulkId}} and {@code GET /batches}.
 * They read the batch store only, make no Common Platform call and are not limited by the caller's
 * placements; the store returns no defendant data, court clerk name or prompt value.
 */
public class BatchReads {

    /** The days {@code GET /batches} looks back when none are given. */
    public static final int DEFAULT_DAYS = 30;
    /** The most days {@code GET /batches} looks back. */
    public static final int MAX_DAYS = 90;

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
        return records.batch(bulkId).orElseThrow(BatchNotFoundException::new);
    }

    /**
     * The batches at a court centre created in the {@code days} × 24 hours before now.
     *
     * @param courtCentreId the court centre
     * @param days          how many days back, 1 to 90; null for {@link #DEFAULT_DAYS}
     * @return the batches, newest first, then by {@code bulkId}
     * @throws InvalidFilterException when the court is missing or {@code days} is outside 1 to 90
     */
    public List<BatchSummaryView> atCourt(final UUID courtCentreId, final Integer days) {
        final int lookBack = days == null ? DEFAULT_DAYS : days;
        if (courtCentreId == null || lookBack < 1 || lookBack > MAX_DAYS) {
            throw new InvalidFilterException("court is required and days must be from 1 to " + MAX_DAYS);
        }
        return records.atCourt(courtCentreId, lookBack);
    }
}

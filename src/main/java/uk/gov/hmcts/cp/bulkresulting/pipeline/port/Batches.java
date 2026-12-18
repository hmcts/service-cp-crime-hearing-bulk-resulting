package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareBatch;

/** What the pipeline reads of a batch beyond the claim's facts: the share's template and clerk (003 FR-024). */
public interface Batches {

    /**
     * The batch's stored template and clerk profile, as 003 stored them; neither ever changes.
     *
     * @param bulkId the batch
     * @return the template and clerk; a stored value that cannot be read is a store fault, never guessed
     */
    ShareBatch shareBatch(UUID bulkId);
}

package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import java.util.UUID;

/**
 * A batch as the hooks name it: its id, for a bean that writes the batch's own row, and its log
 * reference (the {@code batchRef} when the bulkId is withheld, otherwise the bulkId), the only one a
 * log line, meter or event may carry.
 *
 * @param bulkId the batch's id
 * @param logRef the batch's log reference
 */
public record BulkRef(UUID bulkId, UUID logRef) {
}

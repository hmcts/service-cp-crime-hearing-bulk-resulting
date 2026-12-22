package uk.gov.hmcts.cp.bulkresulting.submit;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A batch in a list, for support (003 FR-027). The status is the stored value, unjudged: the web mapper
 * fails explicitly on one the contract does not define.
 *
 * @param bulkId        the batch id
 * @param reference     the batch's telemetry reference ({@link BatchView#reference()})
 * @param createdAt     when the batch was created
 * @param createdBy     the submitter's user id
 * @param hearingDate   the hearing date
 * @param status        the stored batch status
 * @param hearingCount  the stored hearing count, unjudged
 * @param notTakenCount the stored not-taken count, unjudged
 */
public record BatchSummaryView(UUID bulkId, String reference, Instant createdAt, UUID createdBy,
                               LocalDate hearingDate, String status, int hearingCount, int notTakenCount) {
}

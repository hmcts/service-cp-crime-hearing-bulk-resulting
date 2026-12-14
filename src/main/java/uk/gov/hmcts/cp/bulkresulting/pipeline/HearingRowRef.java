package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.util.UUID;

/**
 * One hearing row: the unit of work.
 *
 * @param bulkId    the batch
 * @param hearingId the hearing
 */
public record HearingRowRef(UUID bulkId, UUID hearingId) {
}

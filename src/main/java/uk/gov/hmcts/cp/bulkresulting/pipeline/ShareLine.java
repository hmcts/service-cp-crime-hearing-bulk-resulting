package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.UUID;

/**
 * One line of hearing's {@code get-share-result-v2} answer, as far as the shared-day rule reads it.
 *
 * @param resultLineId the line
 * @param offenceId    its offence
 * @param sharedDate   the date it was shared, or null when it is not shared
 * @param sharerId     {@code delegatedPowers.userId}, or null when absent
 */
public record ShareLine(UUID resultLineId, UUID offenceId, LocalDate sharedDate, UUID sharerId) {
}

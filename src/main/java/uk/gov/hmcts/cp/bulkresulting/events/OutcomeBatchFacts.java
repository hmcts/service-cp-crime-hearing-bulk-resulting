package uk.gov.hmcts.cp.bulkresulting.events;

import java.time.LocalDate;
import java.util.UUID;

/**
 * The batch's facts the outcome rules need, as the applying transaction reads them (005 plan.md,
 * Transaction boundary).
 *
 * @param createdBy         the submitter, as whom the STATE "207" read is made
 * @param hearingDate       the batch's hearing date
 * @param status            the batch status
 * @param templateLineCount the stored template's line count, for this batch's result line ids
 * @param batchRef          the batch reference logged in place of the bulk id, or null
 */
public record OutcomeBatchFacts(UUID createdBy, LocalDate hearingDate, String status, int templateLineCount,
                                UUID batchRef) {
}

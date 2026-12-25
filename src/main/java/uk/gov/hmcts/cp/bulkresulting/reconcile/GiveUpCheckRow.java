package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;

/**
 * A snapshot of one unverified NOT_SHARED give-up and its batch, read for one run (006 data-model.md,
 * Give-up check states; FR-021a). Every change made from it is re-checked by a compare-and-set on
 * {@code row_version} and {@code status = 'NOT_SHARED'}, so a late success wins.
 *
 * @param bulkId               the batch
 * @param batchRef             the batch's {@code batch_ref}, or null
 * @param hearingId            the hearing
 * @param rowVersion           {@code row_version}
 * @param step                 the step the row stopped at
 * @param attempt              the row's attempt
 * @param targetOffenceIds     the offence ids in {@code read_targets}
 * @param commandCorrelationId {@code command_correlation_id}, or null
 * @param failureDetail        {@code failure_detail}, holding the park the row had, or null
 * @param givenUpAt            {@code given_up_at}
 * @param giveUpCheckedAt      {@code give_up_checked_at}
 * @param createdBy            the batch's submitter
 * @param hearingDate          the batch's hearing date
 * @param templateLineCount    the batch's template line count, or null when its template is not a JSON array
 * @param periodEnded          {@code clock_timestamp() >= given_up_at + verificationPeriod}
 */
public record GiveUpCheckRow(UUID bulkId, UUID batchRef, UUID hearingId, int rowVersion, Step step, int attempt,
                             Set<UUID> targetOffenceIds, String commandCorrelationId, String failureDetail,
                             Instant givenUpAt, Instant giveUpCheckedAt, UUID createdBy, LocalDate hearingDate,
                             Integer templateLineCount, boolean periodEnded) implements HearingReadKey {

    /**
     * Copies the set.
     *
     * @param bulkId               the batch
     * @param batchRef             the batch's reference, or null
     * @param hearingId            the hearing
     * @param rowVersion           the row version
     * @param step                 the step
     * @param attempt              the attempt
     * @param targetOffenceIds     the target offences
     * @param commandCorrelationId the current command's correlation id
     * @param failureDetail        the failure detail
     * @param givenUpAt            when given up
     * @param giveUpCheckedAt      when last checked
     * @param createdBy            the submitter
     * @param hearingDate          the hearing date
     * @param templateLineCount    the template line count, or null
     * @param periodEnded          the verification-period flag
     */
    public GiveUpCheckRow {
        targetOffenceIds = Set.copyOf(targetOffenceIds);
    }

    /**
     * The batch as the hooks and log lines name it.
     *
     * @return the reference
     */
    public BulkRef bulkRef() {
        return new BulkRef(bulkId, batchRef == null ? bulkId : batchRef);
    }
}

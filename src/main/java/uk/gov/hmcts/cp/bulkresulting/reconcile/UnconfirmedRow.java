package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;

/**
 * A snapshot of one UNCONFIRMED row and its batch, read for one run (006 data-model.md, Columns used,
 * Timing and When each read is made). Every decision made from it is re-checked by the compare-and-set
 * of the write that acts on it. The three flags are computed on the database clock by the query.
 *
 * @param bulkId                the batch
 * @param batchRef              the batch's {@code batch_ref}, which replaces the bulkId in logs; or null
 * @param hearingId             the hearing
 * @param rowVersion            {@code row_version}
 * @param status                {@code status} (UNCONFIRMED when read)
 * @param step                  the step the row stopped at
 * @param attempt               the row's attempt
 * @param versionRead           {@code version_read}, or null
 * @param targetOffenceIds      the offence ids in {@code read_targets}
 * @param confirmedDefendantIds {@code confirmed_defendant_ids}
 * @param shareSent             whether {@code share_correlation_ids} is not empty
 * @param commandCorrelationId  {@code command_correlation_id}, or null
 * @param park                  the park in {@code failure_code}, or none
 * @param failureDetail         {@code failure_detail}, or null
 * @param resumedAt             {@code resumed_at}, or null
 * @param firstUnconfirmedAt    F: {@code COALESCE(first_unconfirmed_at, updated_at)}
 * @param lastUnconfirmedAt     L: {@code COALESCE(last_unconfirmed_at, updated_at)}
 * @param createdBy             the batch's submitter: {@code CJSCPPUID} on every read
 * @param hearingDate           the batch's hearing date, the day read
 * @param templateLineCount     the batch's template line count, or null when its template is not a JSON array
 * @param ownedAtNextVersion    whether {@code bulk_draft_owner} names this batch at {@code version_read + 1}
 * @param settleDelayPassed     {@code clock_timestamp() >= L + eventWait}
 * @param budgetEnded           {@code clock_timestamp() >= F + giveUpBudget}
 * @param deadlinePassed        {@code clock_timestamp() >= D}, {@code D = GREATEST(F + giveUpBudget, L + eventWait)}
 */
public record UnconfirmedRow(UUID bulkId, UUID batchRef, UUID hearingId, int rowVersion, String status, Step step,
                             int attempt, Integer versionRead, Set<UUID> targetOffenceIds,
                             List<UUID> confirmedDefendantIds, boolean shareSent, String commandCorrelationId,
                             Park park, String failureDetail, Instant resumedAt, Instant firstUnconfirmedAt,
                             Instant lastUnconfirmedAt, UUID createdBy, LocalDate hearingDate, Integer templateLineCount,
                             boolean ownedAtNextVersion, boolean settleDelayPassed, boolean budgetEnded,
                             boolean deadlinePassed) {

    /**
     * Copies the collections.
     *
     * @param bulkId                the batch
     * @param batchRef              the batch's reference, or null
     * @param hearingId             the hearing
     * @param rowVersion            the row version
     * @param status                the status
     * @param step                  the step
     * @param attempt               the attempt
     * @param versionRead           the version read
     * @param targetOffenceIds      the target offences
     * @param confirmedDefendantIds the confirmed defendants
     * @param shareSent             whether a share may have been sent
     * @param commandCorrelationId  the current command's correlation id
     * @param park                  the park
     * @param failureDetail         the failure detail
     * @param resumedAt             when resumed
     * @param firstUnconfirmedAt    F
     * @param lastUnconfirmedAt     L
     * @param createdBy             the submitter
     * @param hearingDate           the hearing date
     * @param templateLineCount     the template line count, or null
     * @param ownedAtNextVersion    the ownership flag
     * @param settleDelayPassed     the settle-delay flag
     * @param budgetEnded           the budget flag
     * @param deadlinePassed        the deadline flag
     */
    public UnconfirmedRow {
        targetOffenceIds = Set.copyOf(targetOffenceIds);
        confirmedDefendantIds = List.copyOf(confirmedDefendantIds);
    }

    /**
     * The batch as the hooks and log lines name it: the {@code batchRef} where the bulkId is withheld.
     *
     * @return the reference
     */
    public BulkRef bulkRef() {
        return new BulkRef(bulkId, batchRef == null ? bulkId : batchRef);
    }
}

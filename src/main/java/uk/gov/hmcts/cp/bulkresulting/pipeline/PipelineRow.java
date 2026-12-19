package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * A claimed hearing row, as read in the claim transaction.
 *
 * @param ref                     the row
 * @param rowVersion              the compare-and-set version read at claim
 * @param claimToken              this worker's claim
 * @param step                    the step, or null when not read
 * @param attempt                 the attempt, from 1
 * @param attempts                tries of the current step (back-off)
 * @param pendingDefendantId      the defendant whose attendance is awaited, or null
 * @param confirmedDefendantIds   defendants whose attendance 005 has confirmed in this attempt
 * @param commandCorrelationId    the current command's correlation id, or null
 * @param repeatUsedCorrelationId the attendance-repeat marker, or null
 * @param readTargets             the ids read
 * @param inflightSlot            the slot held, from the claim
 * @param budgetSpent             true when a retry's 15-minute budget has run out (FR-035)
 * @param recheckPassed           true when the access re-check has passed ({@code recheck_passed_at} set)
 * @param batch                   the batch's facts
 * @param claimDeadlineAt         the processing deadline D ({@code claim_deadline_at}, database clock),
 *                                from which the store computes each statement's allowance
 * @param deadlineNanos           the worker's own deadline on the monotonic clock: the processing
 *                                deadline from just before the claim transaction was sent, never after D
 * @param stepAge                 the time since the step started ({@code step_started_at}), on the
 *                                database clock at the claim, or null when no step has started
 * @param versionRead             the draft version the read step found, L ({@code version_read}), or null
 *                                when the row has not been read; the share is sent at L + 1
 */
public record PipelineRow(HearingRowRef ref, int rowVersion, UUID claimToken, Step step, int attempt, int attempts,
                          UUID pendingDefendantId, List<UUID> confirmedDefendantIds, String commandCorrelationId,
                          String repeatUsedCorrelationId, ReadTargets readTargets, Integer inflightSlot,
                          boolean budgetSpent, boolean recheckPassed, BatchFacts batch,
                          OffsetDateTime claimDeadlineAt, long deadlineNanos, Duration stepAge,
                          Integer versionRead) {

    /**
     * Copies the list.
     *
     * @param ref                     the row
     * @param rowVersion              the version
     * @param claimToken              the claim
     * @param step                    the step
     * @param attempt                 the attempt
     * @param attempts                the tries
     * @param pendingDefendantId      the awaited defendant
     * @param confirmedDefendantIds   the confirmed defendants
     * @param commandCorrelationId    the current correlation id
     * @param repeatUsedCorrelationId the repeat marker
     * @param readTargets             the ids read
     * @param inflightSlot            the slot
     * @param budgetSpent             whether the budget is spent
     * @param recheckPassed           whether the re-check has passed
     * @param batch                   the batch
     * @param claimDeadlineAt         D, on the database clock
     * @param deadlineNanos           the monotonic deadline
     * @param stepAge                 the time since the step started, or null
     * @param versionRead             L, or null when not read
     */
    public PipelineRow {
        confirmedDefendantIds = List.copyOf(confirmedDefendantIds);
    }
}

package uk.gov.hmcts.cp.bulkresulting.events;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;

/**
 * The hearing row as the applying transaction reads it.
 *
 * @param status                  the row status
 * @param failureCode             the failure code, or null
 * @param step                    the step, or null
 * @param attempt                 the attempt
 * @param pendingDefendantId      the defendant awaited, or null
 * @param confirmedDefendantIds   defendants confirmed in this attempt
 * @param commandCorrelationId    the current command's id, or null
 * @param repeatUsedCorrelationId the repeat marker, or null
 * @param readTargets             the ids read, each defendant's offence ids included, or null before the read
 * @param rowVersion              the version
 * @param shareCorrelationIds     every share id recorded as sent, in any attempt
 * @param versionRead             the draft version read (L), or null before the read
 * @param inflightSlot            the slot held, or null
 * @param stepStartedAt           when the current step started, or null
 * @param firstUnconfirmedAt      when the row first went UNCONFIRMED, or null
 * @param batch                   the batch's facts
 */
public record HearingRowState(String status, String failureCode, Step step, int attempt, UUID pendingDefendantId,
                              List<UUID> confirmedDefendantIds, String commandCorrelationId,
                              String repeatUsedCorrelationId, ReadTargets readTargets, int rowVersion,
                              List<String> shareCorrelationIds, Integer versionRead, Integer inflightSlot,
                              OffsetDateTime stepStartedAt, OffsetDateTime firstUnconfirmedAt,
                              OutcomeBatchFacts batch) {

    /** The statuses that are not final: every other status is final ({@link #isFinal()}). */
    public static final List<String> OPEN = List.of("PENDING", "IN_PROGRESS", "UNCONFIRMED");

    /**
     * Copies the list.
     *
     * @param status                  status
     * @param failureCode             code
     * @param step                    step
     * @param attempt                 attempt
     * @param pendingDefendantId      awaited
     * @param confirmedDefendantIds   confirmed
     * @param commandCorrelationId    id
     * @param repeatUsedCorrelationId marker
     * @param readTargets             targets
     * @param rowVersion              version
     * @param shareCorrelationIds     share ids
     * @param versionRead             L
     * @param inflightSlot            slot
     * @param stepStartedAt           step start
     * @param firstUnconfirmedAt      first UNCONFIRMED time
     * @param batch                   batch facts
     */
    public HearingRowState {
        confirmedDefendantIds = List.copyOf(confirmedDefendantIds);
        shareCorrelationIds = List.copyOf(shareCorrelationIds);
    }

    /**
     * Whether the status is final.
     *
     * @return true for any status but PENDING, IN_PROGRESS and UNCONFIRMED
     */
    public boolean isFinal() {
        return !OPEN.contains(status);
    }

    /**
     * Whether 005 parked the row: UNCONFIRMED with a park code.
     *
     * @return true when parked
     */
    public boolean isParked() {
        return "UNCONFIRMED".equals(status) && failureCode != null;
    }
}

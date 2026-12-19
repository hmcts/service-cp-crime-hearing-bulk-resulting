package uk.gov.hmcts.cp.bulkresulting.events;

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
 * @param readTargets             the ids read, or null before the read
 * @param rowVersion              the version
 */
public record HearingRowState(String status, String failureCode, Step step, int attempt, UUID pendingDefendantId,
                              List<UUID> confirmedDefendantIds, String commandCorrelationId,
                              String repeatUsedCorrelationId, ReadTargets readTargets, int rowVersion) {

    private static final List<String> OPEN = List.of("PENDING", "IN_PROGRESS", "UNCONFIRMED");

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
     */
    public HearingRowState {
        confirmedDefendantIds = List.copyOf(confirmedDefendantIds);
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

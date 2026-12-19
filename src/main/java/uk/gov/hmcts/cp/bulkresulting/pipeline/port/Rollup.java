package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

/**
 * A batch's roll-up: its status and counts (FR-014).
 *
 * @param status        the batch status
 * @param hearingCount  every row
 * @param notTakenCount NOT_TAKEN rows
 * @param doneCount     SUCCESS and SHARED_ELSEWHERE rows
 * @param failedCount   rows in every other final status
 */
public record Rollup(String status, int hearingCount, int notTakenCount, int doneCount, int failedCount) {
}

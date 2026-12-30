package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;

/**
 * A hearing given up (006 FR-019, FR-021; plan.md, Logging), as {@code ReconcileObserver.hearingGivenUp}
 * is told of it. Identifiers and bounded values only.
 *
 * @param bulkRef              the batch
 * @param hearingId            the hearing
 * @param lastStep             the step the row stopped at
 * @param attempt              the row's attempt
 * @param resultingStatus      NOT_SHARED, or SHARED_ELSEWHERE for an ALL_TARGETS_SHARED_PENDING park
 * @param failureCode          OUTCOME_NOT_CONFIRMED, or UNATTRIBUTED
 * @param park                 the park the row held (CONFLICT_PENDING or ALL_TARGETS_SHARED_PENDING), or null
 * @param verified             for NOT_SHARED, whether a read showed the day not shared; null otherwise
 * @param lastCommandReference the last command's checked reference (004 FR-043), only when the step shows it sent; or null
 * @param draftRead            whether the give-up's draft read was made
 */
public record GiveUpEvent(BulkRef bulkRef, UUID hearingId, Step lastStep, int attempt, String resultingStatus,
                          String failureCode, String park, Boolean verified, String lastCommandReference,
                          boolean draftRead) {
}

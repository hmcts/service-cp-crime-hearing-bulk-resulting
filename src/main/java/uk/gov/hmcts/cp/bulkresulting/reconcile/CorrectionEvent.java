package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;

/**
 * An unverified give-up a later check found shared with this batch's lines (006 FR-021a; plan.md,
 * Logging), as {@code ReconcileObserver.giveUpCorrected} is told of it. Identifiers and bounded values
 * only.
 *
 * @param bulkRef              the batch
 * @param hearingId            the hearing
 * @param previousStatus       the status before (NOT_SHARED)
 * @param newStatus            the status after (SUCCESS)
 * @param lastStep             the step the row stopped at
 * @param attempt              the row's attempt
 * @param lastCommandReference the last command's checked reference (004 FR-043), only when the step shows it sent; or null
 */
public record CorrectionEvent(BulkRef bulkRef, UUID hearingId, String previousStatus, String newStatus,
                              Step lastStep, int attempt, String lastCommandReference) {
}

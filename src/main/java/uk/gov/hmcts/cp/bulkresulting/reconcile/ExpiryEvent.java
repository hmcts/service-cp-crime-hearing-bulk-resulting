package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;

/**
 * An unverified give-up whose verification period ended unread (006 FR-021a, US3 scenario 9; plan.md,
 * Logging), as {@code ReconcileObserver.giveUpExpired} is told of it. Identifiers and bounded values
 * only.
 *
 * @param bulkRef              the batch
 * @param hearingId            the hearing
 * @param lastStep             the step the row stopped at
 * @param attempt              the row's attempt
 * @param lastCommandReference the last command's checked reference (004 FR-043), only when the step shows it sent; or null
 * @param failureCode          the row's failure code (OUTCOME_NOT_CONFIRMED)
 * @param park                 the park the row held before its give-up, or null
 */
public record ExpiryEvent(BulkRef bulkRef, UUID hearingId, Step lastStep, int attempt, String lastCommandReference,
                          String failureCode, String park) {
}

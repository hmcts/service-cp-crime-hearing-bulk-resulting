package uk.gov.hmcts.cp.bulkresulting.reconcile;

import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitDecision;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;

/**
 * 006's expired-wait rule behind 004's port (006 plan.md, Expired waits; FR-002). Pure: it writes
 * nothing and reads nothing but its arguments.
 */
public class ReconcileExpiredWaitRule implements ExpiredWaitRule {

    @Override
    public ExpiredWaitDecision decide(final Step step, final String currentCorrelationId, final String repeatMarker) {
        return ExpiredWaitDecision.WAIT;
    }
}

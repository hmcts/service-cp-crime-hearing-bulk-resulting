package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.util.Objects;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitDecision;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;

/**
 * 006's expired-wait rule behind 004's port (006 plan.md, Expired waits; FR-002). Pure: it writes
 * nothing and reads nothing but its arguments. An attendance whose current id has not yet been
 * repeated is repeated once, with the same id and value (004 records and sends it; an attendance
 * timed out after sending counts as sent); anything else is moved to UNCONFIRMED. It never answers
 * WAIT.
 */
public class ReconcileExpiredWaitRule implements ExpiredWaitRule {

    @Override
    public ExpiredWaitDecision decide(final Step step, final String currentCorrelationId, final String repeatMarker) {
        final ExpiredWaitDecision decision;
        if (step == Step.ATTENDANCE_SENT && !Objects.equals(repeatMarker, currentCorrelationId)) {
            decision = ExpiredWaitDecision.REPEAT;
        } else {
            decision = ExpiredWaitDecision.UNCONFIRM;
        }
        return decision;
    }
}

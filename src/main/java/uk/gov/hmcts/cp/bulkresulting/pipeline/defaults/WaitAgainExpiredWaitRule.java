package uk.gov.hmcts.cp.bulkresulting.pipeline.defaults;

import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitDecision;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;

/** 004's default: always WAIT, so an expired wait never repeats or unconfirms until 006 lands. */
public class WaitAgainExpiredWaitRule implements ExpiredWaitRule {

    @Override
    public ExpiredWaitDecision decide(final Step step, final String currentCorrelationId, final String repeatMarker) {
        return ExpiredWaitDecision.WAIT;
    }
}

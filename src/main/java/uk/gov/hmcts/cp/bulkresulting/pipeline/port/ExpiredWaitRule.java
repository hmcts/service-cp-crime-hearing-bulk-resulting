package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;

/** Decides an expired wait (row-contract.md); pure, writes nothing. 006 supplies the real rule. */
public interface ExpiredWaitRule {

    /**
     * The decision.
     *
     * @param step                 the row's step
     * @param currentCorrelationId the current command's id
     * @param repeatMarker         the attendance-repeat marker, or null
     * @return the decision
     */
    ExpiredWaitDecision decide(Step step, String currentCorrelationId, String repeatMarker);
}

package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

/**
 * The one way outcomes reach the pipeline (004 plan, Outcome source): an implementation records each
 * outcome on the row by the row contract. 004 ships an inactive default; 005 supplies the
 * subscription's.
 */
public interface OutcomeSource {

    /**
     * Whether the source has started since start-up; read by the dispatch gate at each poll. Not a
     * liveness probe.
     *
     * @return true once started
     */
    boolean active();
}

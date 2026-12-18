package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

/**
 * Whether this instance may poll at all (004 plan.md, Readiness): checked by the poller before the
 * dispatch gate. 004's default is open while the application accepts traffic; 007 supplies a
 * replacement bean backed by its readiness gate, and 006's reconcile scheduler uses the same port.
 */
public interface PollGate {

    /**
     * Checked at every poll, before the dispatch gate.
     *
     * @return true when the instance may poll
     */
    boolean open();
}

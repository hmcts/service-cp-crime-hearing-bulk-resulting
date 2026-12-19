package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

/** Whether the poller may claim rows at this poll (004 FR-008a). */
public interface DispatchGate {

    /**
     * Checked at every poll.
     *
     * @return true when rows may be claimed
     */
    boolean open();
}

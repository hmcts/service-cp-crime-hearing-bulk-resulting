package uk.gov.hmcts.cp.bulkresulting.scheduling;

import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PollGate;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLock;

/**
 * Fires reconcile's runs (006 plan.md, Run, lock and fence; FR-005).
 */
public class ReconcileScheduler implements ApplicationListener<ContextClosedEvent> {

    private final RunLock lock;
    private final ReconcileRunner runner;
    private final PollGate pollGate;

    /**
     * Creates the scheduler.
     *
     * @param lock     the run's lease
     * @param runner   one run
     * @param pollGate 004's poll gate
     */
    public ReconcileScheduler(final RunLock lock, final ReconcileRunner runner, final PollGate pollGate) {
        this.lock = lock;
        this.runner = runner;
        this.pollGate = pollGate;
    }

    /** One firing. */
    public void fire() {
        // Seam (006 tasks.md, T020): the firing lands in T021.
    }

    @Override
    public void onApplicationEvent(final ContextClosedEvent event) {
        // Seam (006 tasks.md, T020): the closing flag lands in T021.
    }
}

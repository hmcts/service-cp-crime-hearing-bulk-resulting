package uk.gov.hmcts.cp.bulkresulting.scheduling;

import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.scheduling.annotation.Scheduled;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PollGate;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLock;

/**
 * Fires reconcile's runs (006 plan.md, Run, lock and fence; FR-005): at a fixed rate of
 * {@code bulkresulting.reconcile.interval}, first after one interval, on Spring Boot's own task
 * scheduler (enabled on {@code PipelineConfiguration}). A firing runs only while 004's poll gate is
 * open and the context is not closing. It never asks 004's dispatch gate: reconcile sends no command,
 * so it keeps settling, giving up and freeing slots while dispatch is off. A firing that cannot take
 * the lease is skipped; a lease taken is released in {@code finally}.
 */
public class ReconcileScheduler implements ApplicationListener<ContextClosedEvent>, ApplicationContextAware {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReconcileScheduler.class);

    private final RunLock lock;
    private final ReconcileRunner runner;
    private final PollGate pollGate;
    private volatile boolean closing;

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

    /** One firing: a run under the lease, when the gate is open and the lease free. */
    @Scheduled(initialDelayString = "${bulkresulting.reconcile.interval}",
            fixedRateString = "${bulkresulting.reconcile.interval}")
    public void fire() {
        if (!closing && pollGate.open()) {
            final Optional<RunLease> lease = lock.acquire();
            if (lease.isPresent()) {
                try {
                    runner.run(lease.get());
                } finally {
                    lock.release(lease.get());
                }
            } else {
                LOGGER.debug("Reconcile run skipped: the lease is held");
            }
        }
    }

    @Override
    public void setApplicationContext(final ApplicationContext applicationContext) {
        // Not used yet.
    }

    @Override
    public void onApplicationEvent(final ContextClosedEvent event) {
        closing = true;
    }
}

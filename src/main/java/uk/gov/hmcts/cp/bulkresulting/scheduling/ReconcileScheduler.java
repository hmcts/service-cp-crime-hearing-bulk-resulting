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
 * {@code bulkresulting.reconcile.interval}, first after one interval, on reconcile's own one-thread task
 * scheduler ({@link #TASK_SCHEDULER}). A firing runs only while 004's poll
 * gate is open and its own context is not closing; that context's closed event stops a run under way
 * between rows. It never asks 004's dispatch gate: reconcile sends no command, so it keeps settling,
 * giving up and freeing slots while dispatch is off. A firing that cannot take the lease is skipped; a
 * lease taken is released in {@code finally}, a failed release logged once.
 */
public class ReconcileScheduler implements ApplicationListener<ContextClosedEvent>, ApplicationContextAware {

    /** The name of reconcile's own task scheduler, which {@link #fire()} names. */
    public static final String TASK_SCHEDULER = "reconcileTaskScheduler";

    private static final Logger LOGGER = LoggerFactory.getLogger(ReconcileScheduler.class);

    private final RunLock lock;
    private final ReconcileRunner runner;
    private final PollGate pollGate;
    private volatile boolean closing;
    private ApplicationContext context;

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
            fixedRateString = "${bulkresulting.reconcile.interval}", scheduler = TASK_SCHEDULER)
    public void fire() {
        if (!closing && pollGate.open()) {
            final Optional<RunLease> lease = lock.acquire();
            if (lease.isPresent()) {
                try {
                    runner.run(lease.get());
                } finally {
                    release(lease.get());
                }
            } else {
                LOGGER.debug("Reconcile run skipped: the lease is held");
            }
        }
    }

    /**
     * Releases the lease. A failed release is logged once and not thrown: the lease lapses at its own
     * {@code lock_until} (a release only shortens the hold to the least one), and throwing from
     * {@code finally} would hide the runner's own failure.
     */
    // The lock port may fail with any unchecked failure (the JDBC lock's DataAccessException among them),
    // and none may escape finally over the runner's own.
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private void release(final RunLease lease) {
        try {
            lock.release(lease);
        } catch (final RuntimeException failed) {
            LOGGER.warn("Reconcile lease release failed: failure={}", failed.getClass().getSimpleName(), failed);
        }
    }

    @Override
    public void setApplicationContext(final ApplicationContext applicationContext) {
        this.context = applicationContext;
    }

    /**
     * Its own context closing: no firing starts after it, and a run under way stops between rows. Another
     * context's closed event (a child's, a parent's) changes nothing.
     *
     * @param event the closed event
     */
    @Override
    public void onApplicationEvent(final ContextClosedEvent event) {
        if (event.getApplicationContext().equals(context)) {
            closing = true;
            runner.stop();
        }
    }
}

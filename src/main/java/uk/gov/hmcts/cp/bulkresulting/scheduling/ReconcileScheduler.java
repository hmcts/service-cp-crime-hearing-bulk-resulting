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
 * gate is open and its own context is not closing; that context's closed event stops a run under way,
 * a wait on a read still unanswered included, so the run ends promptly and the scheduler's stop waits only
 * for that. It never asks 004's dispatch gate: reconcile sends no command, so it keeps settling,
 * giving up and freeing slots while dispatch is off. A firing that cannot take the lease is skipped; a
 * lease taken is released however the run ends: a failed release is thrown after a run that ended, and
 * after a run that threw is logged once and added to the run's failure, which is thrown on.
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
                runUnder(lease.get());
            } else {
                LOGGER.debug("Reconcile run skipped: the lease is held");
            }
        }
    }

    /**
     * Runs under the lease, then releases it. A failed release after a run that ended is thrown, so the
     * task scheduler records it (the lease lapses at its own {@code lock_until} meanwhile). After a run
     * that threw, the release is still made; its failure is logged once and added to the run's own
     * failure as suppressed, so it never hides it, and the run's failure is thrown on.
     */
    // The run may end with any failure, an Error included, and the lease must be released after each; the
    // failure is always thrown on, with a failed release added to it.
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private void runUnder(final RunLease lease) {
        try {
            runner.run(lease);
        } catch (final Throwable runFailed) {
            releaseAfter(lease, runFailed);
            throw runFailed;
        }
        lock.release(lease);
    }

    /** Releases the lease after a run that threw: a failed release is logged once and added to the run's failure. */
    // The lock port may fail with any unchecked failure (the JDBC lock's DataAccessException among them); it is
    // added to the run's own failure, which is thrown on.
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private void releaseAfter(final RunLease lease, final Throwable runFailed) {
        try {
            lock.release(lease);
        } catch (final RuntimeException failed) {
            LOGGER.warn("Reconcile lease release failed: failure={}", failed.getClass().getSimpleName());
            runFailed.addSuppressed(failed);
        }
    }

    @Override
    public void setApplicationContext(final ApplicationContext applicationContext) {
        this.context = applicationContext;
    }

    /**
     * Its own context closing: no firing starts after it, and a run under way stops, waking a wait on a read
     * still unanswered. Another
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

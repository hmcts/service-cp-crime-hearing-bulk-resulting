package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.util.function.LongSupplier;

/**
 * One reconcile run (006 plan.md, One run; FR-007, FR-011, FR-027).
 */
public class ReconcileRunner {

    private final ReconcileStore store;
    private final HearingRecordReader reader;
    private final ReconcileDecider decider;
    private final ReconcileObserver observer;
    private final ReconcileSettings settings;
    private final LongSupplier nanoTime;

    /**
     * Creates the runner.
     *
     * @param store    the store
     * @param reader   hearing's record
     * @param decider  the decisions
     * @param observer the observation hook
     * @param settings the settings
     * @param nanoTime the monotonic clock
     */
    public ReconcileRunner(final ReconcileStore store, final HearingRecordReader reader, final ReconcileDecider decider,
                           final ReconcileObserver observer, final ReconcileSettings settings,
                           final LongSupplier nanoTime) {
        this.store = store;
        this.reader = reader;
        this.decider = decider;
        this.observer = observer;
        this.settings = settings;
        this.nanoTime = nanoTime;
    }

    /**
     * Runs once under the lease.
     *
     * @param lease the run's lease
     * @return how the run ended
     */
    public RunOutcome run(final RunLease lease) {
        return RunOutcome.COMPLETED;
    }
}

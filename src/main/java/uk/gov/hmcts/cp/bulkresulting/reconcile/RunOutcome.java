package uk.gov.hmcts.cp.bulkresulting.reconcile;

/** How a reconcile run ended (006 plan.md, Run, lock and fence; FR-027): its {@code runResult}. */
public enum RunOutcome {
    /**
     * Every pass ran to its end, or ran out of work; work carried forward because the time left before the
     * cutoff was too little for one more read (the run's own admission, not a worker's) still completes.
     */
    COMPLETED,
    /**
     * A change was refused by the fence (lease lost, the cutoff reached), the cutoff passed with a read
     * open or returned after it, a store query returned after the cutoff, a read's worker found no time
     * left for it, or the run was stopped or interrupted as the service closed; the rest carried forward.
     */
    CUT_OFF,
    /** A database failure other than a lost lock stopped the run. */
    FAILED
}

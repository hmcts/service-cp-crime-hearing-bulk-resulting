package uk.gov.hmcts.cp.bulkresulting.reconcile;

/** How a reconcile run ended (006 plan.md, Run, lock and fence; FR-027): its {@code runResult}. */
public enum RunOutcome {
    /** Every pass ran to its end, or ran out of work. */
    COMPLETED,
    /**
     * A change was refused by the fence (lease lost, the cutoff reached), the cutoff passed with a read
     * open or returned after it, or the run was stopped or interrupted as the service closed; the rest
     * carried forward.
     */
    CUT_OFF,
    /** A database failure other than a lost lock stopped the run. */
    FAILED
}

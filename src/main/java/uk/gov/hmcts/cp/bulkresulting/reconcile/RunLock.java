package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.util.Optional;

/**
 * Reconcile's lease: at most one run at a time across every instance, on the database clock (006
 * FR-005, FR-010; plan.md, Run, lock and fence).
 */
public interface RunLock {

    /**
     * Takes the lease when it has lapsed, in one statement that returns it.
     *
     * @return the lease, or empty when another run holds it
     */
    Optional<RunLease> acquire();

    /**
     * Gives the lease back, keeping it at least its least hold; changes nothing when the lease is no
     * longer this acquisition's (a successor took it over).
     *
     * @param lease the lease acquired
     */
    void release(RunLease lease);
}

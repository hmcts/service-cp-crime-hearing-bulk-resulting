package uk.gov.hmcts.cp.bulkresulting.reconcile;

/**
 * Whether 005 parked an UNCONFIRMED row, and why ({@code failure_code}; 005 FR-015; 006 data-model.md,
 * Settling).
 */
public enum Park {
    /** Not parked. */
    NONE,
    /** Parked on a conflict hearing reported, waiting for the read model to settle. */
    CONFLICT_PENDING,
    /** Parked on hearing's STATE "207" to bulk's own share: every target offence was shared. */
    ALL_TARGETS_SHARED_PENDING
}

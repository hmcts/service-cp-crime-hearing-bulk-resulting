package uk.gov.hmcts.cp.bulkresulting.reconcile;

/** A failure code reconcile writes (006 data-model.md, Settling and Give-up). */
public enum ReconcileFailureCode {
    /** A read refused (401 or 403): NOT_ELIGIBLE. */
    NOT_PERMITTED,
    /** Given up NOT_SHARED at the deadline. */
    OUTCOME_NOT_CONFIRMED,
    /** Given up SHARED_ELSEWHERE from an ALL_TARGETS_SHARED_PENDING park. */
    UNATTRIBUTED
}

package uk.gov.hmcts.cp.bulkresulting.reconcile;

/** A row status reconcile writes on a settle or a give-up (006 data-model.md, Settling and Give-up). */
public enum ReconcileStatus {
    /** The day shared with one of this batch's lines. */
    SUCCESS,
    /** The day shared, none of the lines this batch's, or an unattributed give-up. */
    SHARED_ELSEWHERE,
    /** Given up with the day not shown shared. */
    NOT_SHARED
}

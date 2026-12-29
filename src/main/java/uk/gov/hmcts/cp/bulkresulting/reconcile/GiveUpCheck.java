package uk.gov.hmcts.cp.bulkresulting.reconcile;

/**
 * The state of a NOT_SHARED give-up's checks, {@code bulk_resulting_hearing.give_up_check} (006
 * data-model.md, Give-up check states; FR-021a). V5's CHECK admits exactly these names.
 */
public enum GiveUpCheck {
    /** Given up without proof the day was not shared: checked again, at most once a run. */
    UNVERIFIED,
    /** A read showed the day not shared, or shared by others only: never checked again. */
    VERIFIED,
    /** A check showed the day shared with this batch's lines: the row moved to SUCCESS. */
    CORRECTED,
    /** Still unverified when its verification period ended: never checked again. */
    EXPIRED
}

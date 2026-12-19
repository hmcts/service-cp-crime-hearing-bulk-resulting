package uk.gov.hmcts.cp.bulkresulting.pipeline;

/** The hearing row's step (V1's step values): the last command recorded as sent, or the last outcome. */
public enum Step {
    /** The hearing has been read. */
    READ,
    /** The save has been recorded as sent. */
    DRAFT_SENT,
    /** 005 has recorded the save as confirmed. */
    DRAFT_SAVED,
    /** An attendance has been recorded as sent ({@code pending_defendant_id} names its defendant). */
    ATTENDANCE_SENT,
    /** The share has been recorded as sent. */
    SHARE_SENT
}

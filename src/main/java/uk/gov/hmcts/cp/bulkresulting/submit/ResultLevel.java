package uk.gov.hmcts.cp.bulkresulting.submit;

/** The level a template line's result applies at. */
public enum ResultLevel {
    /** A case-level result. */
    CASE,
    /** A defendant-level result. */
    DEFENDANT,
    /** An offence-level result. */
    OFFENCE
}

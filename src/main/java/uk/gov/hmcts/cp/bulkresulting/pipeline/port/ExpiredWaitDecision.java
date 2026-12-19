package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

/** What a claimed row past its deadline with no outcome does next (row-contract.md). */
public enum ExpiredWaitDecision {
    /** Repeat the attendance, same id and value. */
    REPEAT,
    /** Move the row to UNCONFIRMED through {@link UnconfirmedMove}. */
    UNCONFIRM,
    /** Due one event wait later, still IN_PROGRESS with its slot. */
    WAIT
}

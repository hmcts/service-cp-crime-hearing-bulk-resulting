package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

/** The kind of a claim (plan.md, Claim transaction; 007 {@code bulk.claims{kind}}). */
public enum ClaimKind {
    /** PENDING → IN_PROGRESS, the slot taken. */
    FIRST("first"),
    /** A claim whose previous claim expired unreleased. */
    EXPIRED_RETAKEN("expired_retaken"),
    /** Any other claim. */
    RESUME("resume");

    private final String wire;

    ClaimKind(final String wire) {
        this.wire = wire;
    }

    /**
     * The telemetry value.
     *
     * @return the value
     */
    public String value() {
        return wire;
    }
}

package uk.gov.hmcts.cp.bulkresulting.submit;

import java.io.Serial;

/** A submission refused before any Common Platform call (400, FR-002, FR-004). */
public class SubmitRequestRefusedException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    /** The refusal codes this slice produces. */
    public enum Code {
        /** The body is missing, unreadable or not in the contract's schema, or a list is empty or repeats an id. */
        INVALID_REQUEST,
        /** More hearings than {@code maxBatchSize}. */
        BATCH_SIZE_EXCEEDED
    }

    private final Code code;

    /**
     * Creates the exception.
     *
     * @param code    the refusal code
     * @param message a message safe to show the caller
     */
    public SubmitRequestRefusedException(final Code code, final String message) {
        super(message);
        this.code = code;
    }

    public Code getCode() {
        return code;
    }
}

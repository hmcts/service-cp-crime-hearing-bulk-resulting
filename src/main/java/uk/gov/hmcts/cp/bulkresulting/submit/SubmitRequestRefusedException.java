package uk.gov.hmcts.cp.bulkresulting.submit;

import java.io.Serial;

/**
 * A submission refused for its request (400, FR-002, FR-004) or its court centre (400, FR-007), the
 * request answered with a {@code SubmitRequestProblem}.
 */
public class SubmitRequestRefusedException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    /** The refusal codes. */
    public enum Code {
        /** The body is missing, unreadable or not in the contract's schema, or a list is empty or repeats an id. */
        INVALID_REQUEST,
        /** More hearings than {@code maxBatchSize}. */
        BATCH_SIZE_EXCEEDED,
        /** Reference data holds no organisation unit, or none with an OU code, for the court centre. */
        COURT_NOT_FOUND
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

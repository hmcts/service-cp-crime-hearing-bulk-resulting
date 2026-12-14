package uk.gov.hmcts.cp.bulkresulting.submit;

import java.io.Serial;

/** The batch store could not take the hearings (503 {@code DEPENDENCY_UNAVAILABLE}); nothing was written. */
public class BatchStoreUnavailableException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message a message with no personal data in it
     * @param cause   the store failure
     */
    public BatchStoreUnavailableException(final String message, final Throwable cause) {
        super(message, cause);
    }
}

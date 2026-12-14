package uk.gov.hmcts.cp.bulkresulting.submit;

import java.io.Serial;

/**
 * The submitter's profile could not be read from usersgroups (FR-006): no answer is 503
 * {@code AUTHORISATION_UNAVAILABLE}; a refusal, any other failure or an incomplete profile is 502
 * {@code DEPENDENCY_FAILED}; never 401 or 403.
 */
public class SubmitterProfileException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final boolean unavailable;
    private final int upstreamStatus;

    /**
     * Creates the exception.
     *
     * @param unavailable    true when usersgroups gave no answer
     * @param upstreamStatus usersgroups' status, or 0 when there was no answer
     * @param message        a message with no personal data in it
     */
    public SubmitterProfileException(final boolean unavailable, final int upstreamStatus, final String message) {
        super(message);
        this.unavailable = unavailable;
        this.upstreamStatus = upstreamStatus;
    }

    public boolean isUnavailable() {
        return unavailable;
    }

    public int getUpstreamStatus() {
        return upstreamStatus;
    }
}

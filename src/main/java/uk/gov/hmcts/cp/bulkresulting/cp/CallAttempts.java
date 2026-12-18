package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.Duration;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallAttempt;

/**
 * Builds the pipeline clients' {@link CallAttempt}s for the call hook from what each attempt ended
 * with: the HTTP status, or none, and the bounded failure detail.
 */
final class CallAttempts {

    private static final String ORIGIN = "pipeline";
    private static final int HTTP_OK = 200;
    private static final int HTTP_MULTIPLE_CHOICES = 300;
    private static final int HTTP_UNAUTHORIZED = 401;
    private static final int HTTP_FORBIDDEN = 403;

    private CallAttempts() {
    }

    /**
     * One attempt; the pipeline never retries in process, so each is the first and the last.
     *
     * @param dependency the context
     * @param operation  the CP action name
     * @param step       the pipeline step
     * @param status     the HTTP status, or null when there was no answer
     * @param unreadable whether a 2xx could not be read
     * @param detail     the bounded failure detail ({@code failure=<kind>}), or null
     * @param elapsed    the attempt's duration
     * @return the attempt
     */
    /* default */ static CallAttempt attempt(final String dependency, final String operation, final String step,
                                        final Integer status, final boolean unreadable, final String detail,
                                        final Duration elapsed) {
        final CallAttempt.Outcome outcome;
        if (status == null) {
            outcome = CallAttempt.Outcome.NO_ANSWER;
        } else if (status >= HTTP_OK && status < HTTP_MULTIPLE_CHOICES && !unreadable) {
            outcome = CallAttempt.Outcome.SUCCESS;
        } else if (status == HTTP_UNAUTHORIZED || status == HTTP_FORBIDDEN) {
            outcome = CallAttempt.Outcome.REFUSED;
        } else {
            outcome = CallAttempt.Outcome.FAILED;
        }
        return new CallAttempt(dependency, operation, ORIGIN, step, outcome, status,
                unreadable ? "unreadable" : failureKind(status, detail), elapsed, 1, true);
    }

    /** The telemetry kind of a failure with no answer (007 telemetry.md, {@code failureKind}). */
    private static String failureKind(final Integer status, final String detail) {
        final String kind;
        if (status != null || detail == null) {
            kind = null;
        } else if (detail.endsWith("connection-refused")) {
            kind = "connect_failure";
        } else if (detail.endsWith("send-window")) {
            kind = "send_window";
        } else if (detail.endsWith("timeout")) {
            kind = "timeout";
        } else {
            kind = "reset";
        }
        return kind;
    }
}

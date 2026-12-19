package uk.gov.hmcts.cp.bulkresulting.pipeline;

/** The result of one command, as FR-034 classifies it. */
public sealed interface CallResult permits CallResult.Accepted, CallResult.Uncertain, CallResult.NotSent,
        CallResult.Refused, CallResult.Rejected {

    /** A 2xx: wait for the outcome. */
    record Accepted() implements CallResult {
    }

    /**
     * 408, 429, 5xx, a read timeout, a reset or any failure after a byte may have been written: not
     * resent; wait as if accepted.
     *
     * @param detail the bounded failure detail ({@code status=<n>} or {@code failure=<kind>})
     */
    record Uncertain(String detail) implements CallResult {
    }

    /**
     * Connection refused or connect timeout: shown not to have reached hearing (FR-034a).
     *
     * @param detail the bounded failure detail
     */
    record NotSent(String detail) implements CallResult {
    }

    /**
     * 401 or 403: NOT_ELIGIBLE (NOT_PERMITTED).
     *
     * @param status the status
     */
    record Refused(int status) implements CallResult {
    }

    /**
     * Any other status: TECHNICAL_FAILURE (REQUEST_REJECTED).
     *
     * @param status the status
     */
    record Rejected(int status) implements CallResult {
    }
}

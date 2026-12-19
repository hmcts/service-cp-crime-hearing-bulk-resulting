package uk.gov.hmcts.cp.bulkresulting.pipeline;

/**
 * The result of one query, as FR-034's query column classifies it. The adapter classifies the
 * transport and status only; what an answer means is the read step's.
 *
 * @param <T> what a usable answer holds
 */
public sealed interface QueryResult<T> permits QueryResult.Ok, QueryResult.Refused, QueryResult.Unavailable,
        QueryResult.Rejected, QueryResult.Unreadable {

    /**
     * A 2xx with a usable answer.
     *
     * @param value the answer
     * @param <T>   its type
     */
    record Ok<T>(T value) implements QueryResult<T> {
    }

    /**
     * 401 or 403: NOT_ELIGIBLE (NOT_PERMITTED).
     *
     * @param status the status
     * @param <T>    the answer's type
     */
    record Refused<T>(int status) implements QueryResult<T> {
    }

    /**
     * 408, 429, 5xx, a timeout or a transport failure: back off (FR-035).
     *
     * @param detail the bounded cause ({@code status=<n>} or {@code failure=<kind>})
     * @param <T>    the answer's type
     */
    record Unavailable<T>(String detail) implements QueryResult<T> {
    }

    /**
     * Any other status (3xx, 400, 404, …): TECHNICAL_FAILURE (REQUEST_REJECTED).
     *
     * @param status the status
     * @param <T>    the answer's type
     */
    record Rejected<T>(int status) implements QueryResult<T> {
    }

    /**
     * A 2xx that cannot be read or lacks what the step needs: TECHNICAL_FAILURE (UNREADABLE_RESPONSE).
     *
     * @param <T> the answer's type
     */
    record Unreadable<T>() implements QueryResult<T> {
    }
}

package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import java.time.Duration;

/**
 * One attempt of one CP call, as {@link CallObserver} receives it (007 hook-calls.md): the call's
 * names and bounded values only, never an id, a header or a body.
 *
 * @param dependency  the context ({@code hearing}, {@code referencedata})
 * @param operation   the CP action name (007 contracts/consumed-apis.md, the {@code operation} tag)
 * @param origin      {@code pipeline}
 * @param step        the pipeline step ({@code read}, {@code att}, …)
 * @param outcome     how the attempt ended
 * @param httpStatus  the HTTP status, or null when there was no answer
 * @param failureKind {@code timeout}, {@code connect_failure}, {@code reset}, {@code unreadable} or
 *                    {@code send_window} (the write guard), or null
 * @param elapsed     the attempt's duration
 * @param callAttempt the attempt's number, from 1
 * @param finalAttempt whether no further attempt follows (always true: the pipeline never retries in process)
 */
public record CallAttempt(String dependency, String operation, String origin, String step, Outcome outcome,
                          Integer httpStatus, String failureKind, Duration elapsed, int callAttempt,
                          boolean finalAttempt) {

    /** How an attempt ended (007 {@code bulk.cp.call.duration{outcome}}). */
    public enum Outcome {
        /** A 2xx. */
        SUCCESS,
        /** 401 or 403. */
        REFUSED,
        /** Any other status, or a 2xx that could not be read. */
        FAILED,
        /** No answer: a transport failure, a timeout or the write guard. */
        NO_ANSWER
    }
}

package uk.gov.hmcts.cp.bulkresulting.search;

import java.io.Serial;

/**
 * The hearing date is in the past or beyond the search window (400, HEARING_DATE_OUT_OF_RANGE). Its own
 * handler wins over the {@link InvalidFilterException} handler because Spring picks the closest match by
 * exception depth.
 */
public class HearingDateOutOfRangeException extends InvalidFilterException {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message a message safe to show the caller
     */
    public HearingDateOutOfRangeException(final String message) {
        super(message);
    }
}

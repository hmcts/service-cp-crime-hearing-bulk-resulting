package uk.gov.hmcts.cp.bulkresulting.search;

import java.io.Serial;

/**
 * The business type asked for is not a bulk business type (400, BUSINESS_TYPE_NOT_ALLOWED). Its own
 * handler wins over the {@link InvalidFilterException} handler because Spring picks the closest match by
 * exception depth.
 */
public class BusinessTypeNotAllowedException extends InvalidFilterException {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message a message safe to show the caller
     */
    public BusinessTypeNotAllowedException(final String message) {
        super(message);
    }
}

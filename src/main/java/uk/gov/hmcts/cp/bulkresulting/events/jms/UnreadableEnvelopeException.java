package uk.gov.hmcts.cp.bulkresulting.events.jms;

/** A message that cannot be read as an event: not acknowledged, so redelivered, then dead-lettered. */
public class UnreadableEnvelopeException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message the bounded reason
     */
    public UnreadableEnvelopeException(final String message) {
        super(message);
    }
}

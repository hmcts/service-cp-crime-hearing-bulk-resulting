package uk.gov.hmcts.cp.bulkresulting.events.jms;

/**
 * A message the listener did not take, carrying its {@code CPPNAME} so the error handler can log it.
 * The name is one of the six the selector admits, or null.
 */
public class ListenerFailureException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String eventName;

    /**
     * Creates the exception.
     *
     * @param eventName the message's {@code CPPNAME}, or null
     * @param cause     the failure
     */
    public ListenerFailureException(final String eventName, final Throwable cause) {
        super("A hearing event was not taken", cause);
        this.eventName = eventName;
    }

    /**
     * The message's {@code CPPNAME}.
     *
     * @return the name, or null
     */
    public String getEventName() {
        return eventName;
    }
}

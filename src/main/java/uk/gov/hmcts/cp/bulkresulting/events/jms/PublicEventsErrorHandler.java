package uk.gov.hmcts.cp.bulkresulting.events.jms;

import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.ErrorHandler;

/**
 * Logs a listener failure at WARN with its {@code CPPNAME} and the class names of the cause chain only:
 * never an exception
 * message, a throwable or the body (005 contracts, Errors).
 */
public class PublicEventsErrorHandler implements ErrorHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(PublicEventsErrorHandler.class);
    private static final int MAX_DEPTH = 10;

    @Override
    public void handleError(final Throwable failure) {
        LOGGER.warn("Hearing event not taken, to be redelivered: event={}, causes={}", eventName(failure),
                causes(failure));
    }

    /**
     * The {@code CPPNAME} the listener attached, if any.
     *
     * @param failure the failure
     * @return the name, or {@code unknown}
     */
    /* default */ static String eventName(final Throwable failure) {
        String name = "unknown";
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof ListenerFailureException listener && listener.getEventName() != null) {
                name = listener.getEventName();
            }
        }
        return name;
    }

    /**
     * The class names of the cause chain.
     *
     * @param failure the failure
     * @return the simple class names, outermost first
     */
    /* default */ static List<String> causes(final Throwable failure) {
        final List<String> names = new ArrayList<>();
        for (Throwable current = failure; current != null && names.size() < MAX_DEPTH; current = current.getCause()) {
            names.add(current.getClass().getSimpleName());
        }
        return names;
    }
}

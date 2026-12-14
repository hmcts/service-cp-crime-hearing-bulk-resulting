package uk.gov.hmcts.cp.bulkresulting.support;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.LoggerFactory;

/** Captures the service's log lines (message and arguments, formatted) while a block runs. */
public final class CapturedLogs {

    private CapturedLogs() {
    }

    /**
     * Runs the block and returns every formatted line the service logged meanwhile.
     *
     * @param block the work
     * @return the lines
     */
    public static List<String> during(final Supplier<?> block) {
        final ListAppender<ILoggingEvent> logs = new ListAppender<>();
        final Logger logger = (Logger) LoggerFactory.getLogger("uk.gov.hmcts.cp.bulkresulting");
        logs.start();
        logger.addAppender(logs);
        try {
            block.get();
            return logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        } finally {
            logger.detachAppender(logs);
        }
    }
}

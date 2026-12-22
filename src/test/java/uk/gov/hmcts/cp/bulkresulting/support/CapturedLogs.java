package uk.gov.hmcts.cp.bulkresulting.support;

import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.slf4j.LoggerFactory;

/** Captures the service's log lines (message and arguments, formatted) while a block runs. */
public final class CapturedLogs {

    private static final String SERVICE = "uk.gov.hmcts.cp.bulkresulting";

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
        final Logger logger = (Logger) LoggerFactory.getLogger(SERVICE);
        logs.start();
        logger.addAppender(logs);
        try {
            block.get();
            return logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        } finally {
            logger.detachAppender(logs);
        }
    }

    /**
     * Starts capturing the service's log events, each with its MDC as it was on the thread that logged
     * it, until closed.
     *
     * @return the capture
     */
    public static Capture capture() {
        return new Capture();
    }

    /** The service's log events, with their MDC fixed on the logging thread, while open. */
    public static final class Capture implements AutoCloseable {

        private static final Duration QUIET = Duration.ofMillis(250);
        private static final Duration PATIENCE = Duration.ofSeconds(10);

        private final Logger logger = (Logger) LoggerFactory.getLogger(SERVICE);
        private final ListAppender<ILoggingEvent> appender = new MdcFixingAppender();

        private Capture() {
            appender.start();
            logger.addAppender(appender);
        }

        /**
         * Waits until two polls apart see no new event (a line logged after a commit, on another
         * thread, is still caught), then returns every event captured so far.
         *
         * @return the events
         */
        public List<ILoggingEvent> quietEvents() {
            final AtomicInteger seen = new AtomicInteger(-1);
            await().atMost(PATIENCE).pollInterval(QUIET).until(() -> {
                final int now = size();
                return seen.getAndSet(now) == now;
            });
            synchronized (appender) {
                return List.copyOf(appender.list);
            }
        }

        private int size() {
            // AppenderBase appends while holding the appender's own lock.
            synchronized (appender) {
                return appender.list.size();
            }
        }

        @Override
        public void close() {
            logger.detachAppender(appender);
        }
    }

    /** Fixes each event's MDC on the logging thread; read later, it would be the reading thread's. */
    public static final class MdcFixingAppender extends ListAppender<ILoggingEvent> {

        @Override
        protected void append(final ILoggingEvent event) {
            event.prepareForDeferredProcessing();
            super.append(event);
        }
    }
}

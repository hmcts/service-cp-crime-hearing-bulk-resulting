package uk.gov.hmcts.cp.bulkresulting.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;

@ExtendWith(MockitoExtension.class)
class EventSweepTest {

    private static final String SECRET = "SYNTHETIC-STORED-VALUE";
    private static final KeptEventKey FIRST = new KeptEventKey(UUID.randomUUID(), "public.hearing.draft-result-saved");
    private static final KeptEventKey SECOND = new KeptEventKey(UUID.randomUUID(),
            "public.hearing.defendant-attendance-updated");

    @Mock
    private KeptEventStore store;
    @Mock
    private OutcomeEventApplier applier;

    @AfterEach
    void clearInterrupt() {
        Thread.interrupted();
    }

    private static List<ILoggingEvent> sweepLines(final Runnable work) {
        final Logger logger = (Logger) LoggerFactory.getLogger(EventSweep.class);
        final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            work.run();
        } finally {
            logger.detachAppender(appender);
        }
        return List.copyOf(appender.list);
    }

    @Test
    void an_event_whose_application_throws_should_be_logged_sanitised_and_the_next_still_applied() {
        when(store.due(100)).thenReturn(List.of(FIRST, SECOND));
        doThrow(new IllegalStateException(SECRET)).when(applier).apply(FIRST);
        final EventSweep sweep = new EventSweep(store, applier, 100);

        final List<ILoggingEvent> lines = sweepLines(() -> assertThat(sweep.sweep()).isEqualTo(2));

        verify(applier).apply(FIRST);
        verify(applier).apply(SECOND);
        assertThat(lines).singleElement().satisfies(line -> {
            assertThat(line.getLevel()).isEqualTo(Level.WARN);
            assertThat(line.getFormattedMessage()).isEqualTo("Kept event application stopped in the sweep, left for "
                    + "the next: event=public.hearing.draft-result-saved, cause=IllegalStateException");
            assertThat(line.getThrowableProxy()).isNull();
        });
        assertThat(lines).noneMatch(line -> line.getFormattedMessage().contains(SECRET));
    }

    @Test
    void an_interrupt_should_end_the_sweep_before_its_next_event() {
        when(store.due(100)).thenReturn(List.of(FIRST, SECOND));
        doAnswer(call -> {
            Thread.currentThread().interrupt();
            return null;
        }).when(applier).apply(FIRST);

        new EventSweep(store, applier, 100).sweep();

        verify(applier).apply(FIRST);
        verify(applier, never()).apply(SECOND);
    }

    @Test
    void an_error_should_not_be_caught() {
        when(store.due(100)).thenReturn(List.of(FIRST, SECOND));
        doThrow(new AssertionError("synthetic")).when(applier).apply(FIRST);
        final EventSweep sweep = new EventSweep(store, applier, 100);

        assertThatThrownBy(sweep::sweep).isInstanceOf(AssertionError.class);
        verify(applier, never()).apply(SECOND);
    }
}

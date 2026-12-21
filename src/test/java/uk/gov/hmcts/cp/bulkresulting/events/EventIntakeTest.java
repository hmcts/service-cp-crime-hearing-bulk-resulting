package uk.gov.hmcts.cp.bulkresulting.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.BULK;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D1;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.DAY;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.HEARING;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.attendanceId;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.events.port.IntakeLookup;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;

@ExtendWith(MockitoExtension.class)
class EventIntakeTest {

    private static final String ATTENDANCE = "public.hearing.defendant-attendance-updated";
    private static final PayloadFields GOOD = new PayloadFields(false, HEARING, D1, DAY, null, null, null, null);
    private static final Instant NOW = Instant.parse("2026-12-01T10:00:05Z");

    @Mock
    private IntakeLookup lookup;
    @Mock
    private KeptEventStore store;
    @Mock
    private OutcomeEventApplier applier;
    @Mock
    private OutcomeEventObserver observer;

    private EventIntake intake() {
        return intake(Runnable::run);
    }

    private EventIntake intake(final Executor executor) {
        return new EventIntake(lookup, store, applier, observer, Clock.fixed(NOW, ZoneOffset.UTC), executor);
    }

    /** The intake's own log lines while the block runs, at DEBUG and above. */
    private static List<ILoggingEvent> logged(final Supplier<?> block) {
        final Logger logger = (Logger) LoggerFactory.getLogger(EventIntake.class);
        final Level level = logger.getLevel();
        final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        try {
            block.get();
            return List.copyOf(appender.list);
        } finally {
            logger.setLevel(level);
            logger.detachAppender(appender);
        }
    }

    private void keptWithNoError() {
        when(lookup.keeps(BULK, HEARING, DAY)).thenReturn(true);
        when(store.keep(any(), isNull())).thenReturn(true);
    }

    @Test
    void a_foreign_correlation_id_or_name_should_be_dropped_with_no_read() {
        final EventIntake intake = intake();

        assertThat(intake.accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, "ui-session-1", GOOD))).isFalse();
        assertThat(intake.accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, null, GOOD))).isFalse();
        assertThat(intake.accept(new ReceivedEvent(UUID.randomUUID(), "public.hearing.other", attendanceId(D1), GOOD)))
                .isFalse();
        verifyNoInteractions(lookup, store, applier);
    }

    @Test
    void a_bulk_id_naming_no_row_should_be_dropped_after_one_read() {
        when(lookup.keeps(BULK, HEARING, DAY)).thenReturn(false);

        assertThat(intake().accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1), GOOD))).isFalse();
        verifyNoInteractions(store, applier);
    }

    @Test
    void a_bulk_event_should_be_kept_then_applied() {
        final UUID eventId = UUID.randomUUID();
        when(lookup.keeps(BULK, HEARING, DAY)).thenReturn(true);
        when(store.keep(any(), isNull())).thenReturn(true);

        assertThat(intake().accept(new ReceivedEvent(eventId, ATTENDANCE, attendanceId(D1), GOOD))).isTrue();
        verify(applier).apply(new KeptEventKey(eventId, ATTENDANCE));
    }

    @Test
    void a_redelivery_or_a_malformed_event_should_not_be_handed_to_the_applier() {
        when(lookup.keeps(BULK, HEARING, DAY)).thenReturn(true);
        when(store.keep(any(), isNull())).thenReturn(false);
        when(store.keep(any(), eq(OutcomeRules.MALFORMED_PAYLOAD))).thenReturn(true);
        final List<Runnable> handed = new ArrayList<>();

        intake(handed::add).accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1), GOOD));
        intake(handed::add).accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1),
                new PayloadFields(true, HEARING, D1, null, null, null, null, null)));

        assertThat(handed).isEmpty();
        verify(applier, never()).apply(any());
    }

    @Test
    void a_kept_event_should_be_applied_by_the_executor_not_on_the_callers_thread() {
        final UUID eventId = UUID.randomUUID();
        keptWithNoError();
        final List<Runnable> handed = new ArrayList<>();

        assertThat(intake(handed::add).accept(new ReceivedEvent(eventId, ATTENDANCE, attendanceId(D1), GOOD)))
                .isTrue();
        verify(applier, never()).apply(any());
        verify(observer).messageReceived(ATTENDANCE, true, null);

        assertThat(handed).hasSize(1);
        handed.getFirst().run();
        verify(applier).apply(new KeptEventKey(eventId, ATTENDANCE));
    }

    @Test
    void a_hand_off_the_executor_refuses_should_leave_the_event_kept_for_the_sweep_warning_at_most_once_a_minute() {
        keptWithNoError();
        final EventIntake intake = intake(task -> {
            throw new RejectedExecutionException("full " + HEARING);
        });

        final List<ILoggingEvent> lines = logged(() -> List.of(
                intake.accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1), GOOD)),
                intake.accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1), GOOD))));

        verify(store, times(2)).keep(any(), isNull());
        verify(observer, times(2)).messageReceived(ATTENDANCE, true, null);
        verifyNoInteractions(applier);
        assertThat(lines).extracting(ILoggingEvent::getLevel).containsExactly(Level.WARN, Level.DEBUG);
        assertThat(lines).allSatisfy(line -> {
            assertThat(line.getFormattedMessage()).isEqualTo(
                    "Kept event left for the sweep, the applier took no more: event=" + ATTENDANCE);
            assertThat(line.getThrowableProxy()).isNull();
        });
    }

    @Test
    void a_refused_hand_off_should_warn_again_once_the_interval_has_passed() {
        keptWithNoError();
        final SettableClock clock = new SettableClock();
        final EventIntake intake = new EventIntake(lookup, store, applier, observer, clock, task -> {
            throw new RejectedExecutionException("full");
        });

        final List<ILoggingEvent> lines = logged(() -> {
            intake.accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1), GOOD));
            clock.now = NOW.plus(EventIntake.BUSY_WARNING_INTERVAL).minusMillis(1);
            intake.accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1), GOOD));
            clock.now = NOW.plus(EventIntake.BUSY_WARNING_INTERVAL);
            return intake.accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1), GOOD));
        });

        assertThat(lines).extracting(ILoggingEvent::getLevel).containsExactly(Level.WARN, Level.DEBUG, Level.WARN);
    }

    /** A clock the test moves. */
    private static final class SettableClock extends Clock {

        private Instant now = NOW;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void an_application_that_throws_should_be_logged_with_the_event_name_and_class_name_only() {
        keptWithNoError();
        doThrow(new IllegalStateException("SYNTHETIC-SECRET " + HEARING)).when(applier).apply(any());

        final List<ILoggingEvent> lines = logged(() ->
                intake().accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1), GOOD)));

        assertThat(lines).singleElement().satisfies(line -> {
            assertThat(line.getLevel()).isEqualTo(Level.WARN);
            assertThat(line.getFormattedMessage()).isEqualTo("Kept event application stopped, left for the sweep: "
                    + "event=" + ATTENDANCE + ", cause=IllegalStateException");
            assertThat(line.getThrowableProxy()).isNull();
        });
    }

    @Test
    void an_error_thrown_by_an_application_should_not_be_caught() {
        keptWithNoError();
        doThrow(new AssertionError("synthetic")).when(applier).apply(any());

        assertThatThrownBy(() -> intake().accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1),
                GOOD))).isInstanceOf(AssertionError.class);
    }

    @Test
    void every_message_taken_should_be_told_with_whether_it_was_kept_and_its_lag() {
        final Instant created = NOW.minusSeconds(5);
        when(lookup.keeps(BULK, HEARING, DAY)).thenReturn(true);
        when(store.keep(any(), isNull())).thenReturn(true).thenReturn(false);

        intake().accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, "ui-session-1", GOOD, created));
        intake().accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1), GOOD, created));
        intake().accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1), GOOD, null));

        verify(observer).messageReceived(ATTENDANCE, false, Duration.ofSeconds(5));
        verify(observer).messageReceived(ATTENDANCE, true, Duration.ofSeconds(5));
        verify(observer).messageReceived(ATTENDANCE, false, null);
    }

    @Test
    void a_name_outside_the_six_should_be_told_as_other_so_the_value_stays_bounded() {
        final Instant created = NOW.minusSeconds(2);

        intake().accept(new ReceivedEvent(UUID.randomUUID(), "public.hearing.other", attendanceId(D1), GOOD, created));
        intake().accept(new ReceivedEvent(UUID.randomUUID(), null, "ui-session-1", GOOD, created));

        verify(observer, times(2)).messageReceived("other", false, Duration.ofSeconds(2));
        verify(observer, never()).messageReceived(eq("public.hearing.other"), anyBoolean(), any());
        verifyNoInteractions(lookup, store, applier);
    }
}

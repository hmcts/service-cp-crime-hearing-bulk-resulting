package uk.gov.hmcts.cp.bulkresulting.scheduling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.scheduling.annotation.Scheduled;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DispatchGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PollGate;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLock;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunOutcome;

/**
 * Reconcile's firing (006 FR-005; plan.md, Run, lock and fence): only while 004's poll gate is open and
 * the context is not closing, never asking 004's dispatch gate; a firing that cannot take the lease is
 * skipped with a DEBUG line; the lease is released in {@code finally}; a fixed rate of
 * {@code interval}, first after one interval.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Reconcile's firing (FR-005)")
class ReconcileSchedulerTest {

    private static final Instant LOCKED_AT = Instant.parse("2026-12-23T10:00:00Z");
    private static final RunLease LEASE = new RunLease(LOCKED_AT, LOCKED_AT.plusSeconds(240), "pod-a/0f0f0f0f-0000-4000-8000-000000000001",
            Duration.ofSeconds(30), 0L);

    @Mock
    private RunLock lock;
    @Mock
    private ReconcileRunner runner;
    @Mock
    private PollGate pollGate;
    @Mock
    private DispatchGate dispatchGate;

    private ReconcileScheduler scheduler() {
        return new ReconcileScheduler(lock, runner, pollGate);
    }

    @Test
    @DisplayName("Poll gate open: the lease is taken, the run made, and the lease released")
    void fire_with_the_poll_gate_open_should_run_under_the_lease_and_release_it() {
        when(pollGate.open()).thenReturn(true);
        when(lock.acquire()).thenReturn(Optional.of(LEASE));
        when(runner.run(LEASE)).thenReturn(RunOutcome.COMPLETED);

        scheduler().fire();

        verify(dispatchGate, never()).open();
        final InOrder order = inOrder(lock, runner);
        order.verify(lock).acquire();
        order.verify(runner).run(LEASE);
        order.verify(lock).release(LEASE);
    }

    @Test
    @DisplayName("Dispatch off: the run still proceeds, and the dispatch gate is never asked")
    void fire_should_never_consult_the_dispatch_gate() {
        when(pollGate.open()).thenReturn(true);
        when(lock.acquire()).thenReturn(Optional.of(LEASE));

        scheduler().fire();

        verify(runner).run(LEASE);
        verifyNoInteractions(dispatchGate);
        assertThat(Arrays.stream(ReconcileScheduler.class.getDeclaredFields()).map(Field::getType).toList())
                .as("the scheduler holds no dispatch gate").doesNotContain(DispatchGate.class);
    }

    @Test
    @DisplayName("Poll gate shut: no lease is sought and no run made")
    void fire_with_the_poll_gate_shut_should_do_nothing() {
        when(pollGate.open()).thenReturn(false);

        scheduler().fire();

        verifyNoInteractions(lock, runner);
        verify(pollGate).open();
    }

    @Test
    @DisplayName("Context closing: no lease is sought and no run made, even with the poll gate open")
    void fire_once_the_context_is_closing_should_do_nothing() {
        final ReconcileScheduler scheduler = scheduler();
        scheduler.onApplicationEvent(new ContextClosedEvent(mock(ApplicationContext.class)));

        scheduler.fire();

        verifyNoInteractions(lock, runner);
    }

    @Test
    @DisplayName("Lease held elsewhere: the firing is skipped with a DEBUG line")
    void fire_that_cannot_acquire_should_be_skipped_with_a_debug_line() {
        when(pollGate.open()).thenReturn(true);
        when(lock.acquire()).thenReturn(Optional.empty());
        final Logger logger = (Logger) LoggerFactory.getLogger(ReconcileScheduler.class);
        final Level level = logger.getLevel();
        final ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        logger.setLevel(Level.DEBUG);
        try {
            scheduler().fire();
        } finally {
            logger.detachAppender(logs);
            logger.setLevel(level);
        }

        verify(runner, never()).run(any());
        verify(lock, never()).release(any());
        assertThat(logs.list).as("runner not called; one DEBUG line").singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.DEBUG);
            assertThat(event.getFormattedMessage()).isEqualTo("Reconcile run skipped: the lease is held");
        });
    }

    @Test
    @DisplayName("Runner throws: the lease is still released, and the failure thrown on")
    void fire_should_release_the_lease_when_the_runner_throws() {
        when(pollGate.open()).thenReturn(true);
        when(lock.acquire()).thenReturn(Optional.of(LEASE));
        when(runner.run(LEASE)).thenThrow(new IllegalStateException("synthetic"));

        assertThatThrownBy(() -> scheduler().fire()).as("runner not called").isInstanceOf(IllegalStateException.class);

        verify(lock).release(LEASE);
    }

    @Test
    @DisplayName("A fixed rate of interval, first after one interval")
    void fire_should_be_scheduled_at_a_fixed_rate_of_the_interval() throws NoSuchMethodException {
        final Scheduled schedule = ReconcileScheduler.class.getMethod("fire").getAnnotation(Scheduled.class);

        assertThat(schedule).as("fire is scheduled").isNotNull();
        assertThat(List.of(schedule.fixedRateString(), schedule.initialDelayString()))
                .containsExactly("${bulkresulting.reconcile.interval}", "${bulkresulting.reconcile.interval}");
        assertThat(schedule.fixedDelayString()).isEmpty();
    }
}

package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.scheduling.annotation.EnableScheduling;
import uk.gov.hmcts.cp.bulkresulting.config.ReconcileConfiguration;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.reconcile.HearingReadKey;
import uk.gov.hmcts.cp.bulkresulting.reconcile.HearingRecordReader;
import uk.gov.hmcts.cp.bulkresulting.reconcile.Park;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReadOutcome;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileDecider;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileSettings;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RowDecision;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLock;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunOutcome;
import uk.gov.hmcts.cp.bulkresulting.reconcile.UnconfirmedRow;
import uk.gov.hmcts.cp.bulkresulting.scheduling.ReconcileScheduler;

/**
 * Reconcile's firing as the service closes (006 plan.md, Run, lock and fence): runs fire on reconcile's
 * own one-thread scheduler; closing the context mid-run stops the runner between rows (no new read or
 * change starts), the close waits for it, and the lease is released before the connection pool closes.
 * A small context of its own: reconcile's scheduler configuration, the real {@link ReconcileScheduler}
 * and {@link ReconcileRunner}, and fakes for the lease, the store, the reads and the pool. No database.
 * Every fixture is synthetic.
 */
@DisplayName("Reconcile as the service closes")
class ReconcileShutdownIT {

    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000a01");
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777a01");
    private static final ReadOutcome NO_LINES = new ReadOutcome.ShareLines(List.of());
    private static final Duration PATIENCE = Duration.ofSeconds(20);

    /** The fakes the context's beans share with the test, one set per test. */
    private static final AtomicReference<Fakes> FAKES = new AtomicReference<>();

    private static UnconfirmedRow row(final int number) {
        final Instant then = Instant.parse("2026-12-23T10:00:00Z");
        return new UnconfirmedRow(BULK, null, UUID.fromString("a0000000-0000-4000-8000-%012d".formatted(number)), 3,
                Step.SHARE_SENT, 1, 2, Set.of(), List.of(), true, null, Park.NONE, null, null,
                then, then, SUBMITTER, LocalDate.parse("2026-12-01"), 1, false, true, false, false);
    }

    @Test
    @Timeout(60)
    @DisplayName("Closed mid-run: the run stops between rows, the close waits, and the lease is released before the pool closes")
    void closing_the_context_mid_run_should_stop_between_rows_and_release_before_the_pool_closes() throws Exception {
        final Fakes fakes = new Fakes();
        FAKES.set(fakes);
        final List<UnconfirmedRow> rows = List.of(row(1), row(2), row(3));
        when(fakes.store.unconfirmed()).thenReturn(rows);
        when(fakes.decider.decide(any(), any())).thenReturn(new RowDecision.Unchanged());
        // Closed on the closer's thread mid-run; the resource's own close then does nothing.
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
             ExecutorService closer = Executors.newSingleThreadExecutor()) {
            context.getEnvironment().getPropertySources()
                    .addFirst(new MapPropertySource("reconcile", Map.of("bulkresulting.reconcile.interval", "100")));
            context.register(Shutdown.class);
            context.refresh();
            assertThat(fakes.reading.await(PATIENCE.toSeconds(), TimeUnit.SECONDS)).as("the first read started").isTrue();
            final Future<?> closed = closer.submit(context::close);
            closed.get(PATIENCE.toSeconds(), TimeUnit.SECONDS);

            assertThat(fakes.notYetReleased.get()).as("the close returned only after the lease was released")
                    .isFalse();
        }

        assertThat(fakes.firedOn.get()).as("the thread the run fired on").startsWith("reconcile-");
        assertThat(fakes.read).as("rows read: no new read after the stop").containsExactly(rows.get(0).hearingId());
        verify(fakes.decider, never()).decide(any(), any());
        verify(fakes.observer, times(1)).runFinished(any(), eq(RunOutcome.CUT_OFF), any(), any(), any());
        assertThat(fakes.releases).as("the lease released once").hasValue(1);
        assertThat(fakes.poolClosedAtRelease.get()).as("the pool still open when the lease was released").isFalse();
        assertThat(fakes.poolClosed).as("the pool closed with the context").isTrue();
    }

    /** The fakes one test shares with the context. */
    private static final class Fakes {

        private final ReconcileStore store = mock(ReconcileStore.class);
        private final ReconcileDecider decider = mock(ReconcileDecider.class);
        private final ReconcileObserver observer = mock(ReconcileObserver.class);
        private final CountDownLatch reading = new CountDownLatch(1);
        private final CountDownLatch closing = new CountDownLatch(1);
        private final List<UUID> read = Collections.synchronizedList(new ArrayList<>());
        private final AtomicReference<String> firedOn = new AtomicReference<>();
        private final AtomicInteger releases = new AtomicInteger();
        private final AtomicBoolean poolClosed = new AtomicBoolean();
        private final AtomicReference<Boolean> poolClosedAtRelease = new AtomicReference<>();
        private final AtomicBoolean notYetReleased = new AtomicBoolean(true);
        private final AtomicBoolean leaseTaken = new AtomicBoolean();
    }

    /** The context: reconcile's scheduling, the real scheduler and runner, and the fakes. */
    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @Import(ReconcileConfiguration.Scheduling.class)
    static class Shutdown {

        @Bean
        ReconcileRunner reconcileRunner() {
            final Fakes fakes = FAKES.get();
            final ReconcileSettings settings = new ReconcileSettings(Duration.ofMinutes(5), Duration.ofMinutes(30),
                    Duration.ofMinutes(4), Duration.ofSeconds(30), Duration.ofSeconds(30), Duration.ofSeconds(2),
                    Duration.ofSeconds(10), 1, 10, 50, Duration.ofHours(24), Duration.ofSeconds(60));
            return new ReconcileRunner(fakes.store, new WaitingReader(fakes), fakes.decider, fakes.observer, settings,
                    System::nanoTime);
        }

        @Bean
        ReconcileScheduler reconcileScheduler(final ReconcileRunner runner) {
            return new ReconcileScheduler(new OneLease(FAKES.get()), runner, () -> true);
        }

        @Bean
        ClosingSignal closingSignal() {
            return new ClosingSignal(FAKES.get());
        }

        @Bean
        ConnectionPool pool() {
            return new ConnectionPool(FAKES.get());
        }
    }

    /** One lease, the first time only; its release noted with the pool's state and the thread. */
    private static final class OneLease implements RunLock {

        private final Fakes fakes;

        private OneLease(final Fakes fakes) {
            this.fakes = fakes;
        }

        @Override
        public Optional<RunLease> acquire() {
            final Optional<RunLease> lease;
            if (fakes.leaseTaken.compareAndSet(false, true)) {
                fakes.firedOn.set(Thread.currentThread().getName());
                final Instant now = Instant.parse("2026-12-24T10:00:00Z");
                lease = Optional.of(new RunLease(now, now.plus(Duration.ofMinutes(4)),
                        "pod-a/0f0f0f0f-0000-4000-8000-000000000a01", Duration.ofSeconds(30), System.nanoTime()));
            } else {
                lease = Optional.empty();
            }
            return lease;
        }

        @Override
        public void release(final RunLease lease) {
            fakes.poolClosedAtRelease.set(fakes.poolClosed.get());
            fakes.releases.incrementAndGet();
            fakes.notYetReleased.set(false);
        }
    }

    /** The first read waits until the context has begun to close; later reads answer at once. */
    private static final class WaitingReader implements HearingRecordReader {

        private final Fakes fakes;

        private WaitingReader(final Fakes fakes) {
            this.fakes = fakes;
        }

        @Override
        public ReadOutcome readShare(final HearingReadKey row) {
            fakes.read.add(row.hearingId());
            fakes.reading.countDown();
            try {
                fakes.closing.await(PATIENCE.toSeconds(), TimeUnit.SECONDS);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return NO_LINES;
        }

        @Override
        public ReadOutcome readDraft(final HearingReadKey row) {
            throw new AssertionError("no draft read in this run");
        }
    }

    /**
     * Signals that the context's closed event has been handled by every listener: lifecycle beans stop
     * after that event, this one in the first group, beside the task scheduler.
     */
    private static final class ClosingSignal implements SmartLifecycle {

        private final Fakes fakes;
        private volatile boolean running;

        private ClosingSignal(final Fakes fakes) {
            this.fakes = fakes;
        }

        @Override
        public void start() {
            running = true;
        }

        @Override
        public void stop() {
            running = false;
            fakes.closing.countDown();
        }

        @Override
        public boolean isRunning() {
            return running;
        }
    }

    /** Stands for the connection pool, closed when the context destroys its beans. */
    private static final class ConnectionPool implements DisposableBean {

        private final Fakes fakes;

        private ConnectionPool(final Fakes fakes) {
            this.fakes = fakes;
        }

        @Override
        public void destroy() {
            fakes.poolClosed.set(true);
        }
    }
}

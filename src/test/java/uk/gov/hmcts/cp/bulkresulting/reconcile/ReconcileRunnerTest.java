package uk.gov.hmcts.cp.bulkresulting.reconcile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;

/**
 * One reconcile run, with plain mocks (006 FR-007, FR-011, FR-027; plan.md, One run): the passes in
 * order; a read only when its connect and read timeouts fit before the cutoff on the monotonic clock; at
 * most {@code readsInFlight} reads at once; each row read once; work not reached left and counted as
 * carried forward; a fenced change cut off or failed stopping the run as {@code CUT_OFF} or
 * {@code FAILED}; and {@code runFinished} called exactly once with the outcome and counts. Every
 * fixture is synthetic.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("One reconcile run (FR-007, FR-011, FR-027)")
class ReconcileRunnerTest {

    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000901");
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777901");
    private static final Instant LOCKED_AT = Instant.parse("2026-12-23T10:00:00Z");
    private static final Duration MOST = Duration.ofMinutes(4);
    private static final Duration MARGIN = Duration.ofSeconds(30);
    private static final long ACQUIRED = 1_000_000_000_000L;
    private static final int PER_RUN = 10;
    private static final int MAX_PER_RUN = 50;
    private static final ReadOutcome NO_LINES = new ReadOutcome.ShareLines(List.of());
    private static final UUID RUN_ID = UUID.fromString("0f0f0f0f-0000-4000-8000-000000000001");
    private static final String RUN_LINE = "job run finished";
    private static final RowDecision.CheckOutcome CHECKED_ONLY = new RowDecision.CheckOutcome(null, null, null);

    @Mock
    private ReconcileStore store;
    @Mock
    private HearingRecordReader reader;
    @Mock
    private ReconcileDecider decider;
    @Mock
    private ReconcileObserver observer;

    private final AtomicLong clock = new AtomicLong(ACQUIRED);
    private final RunLease lease = new RunLease(LOCKED_AT, LOCKED_AT.plus(MOST), "pod-a/" + RUN_ID, MARGIN, ACQUIRED);

    @BeforeEach
    void decideNothing() {
        lenient().when(decider.decide(any(), any())).thenReturn(new RowDecision.Unchanged());
        lenient().when(decider.check(any(), any())).thenReturn(CHECKED_ONLY);
    }

    private static ReconcileSettings settings(final int readsInFlight) {
        return new ReconcileSettings(Duration.ofMinutes(5), Duration.ofMinutes(30), MOST, Duration.ofSeconds(30),
                MARGIN, Duration.ofSeconds(2), Duration.ofSeconds(10), readsInFlight, PER_RUN, MAX_PER_RUN,
                Duration.ofHours(24), Duration.ofSeconds(60));
    }

    private ReconcileRunner runner(final HearingRecordReader hearing, final int readsInFlight) {
        return new ReconcileRunner(store, hearing, decider, observer, settings(readsInFlight), clock::get);
    }

    /** Settings whose connect and read timeouts are a millisecond each, so a read fits in a short time left. */
    private static ReconcileSettings shortReads(final int readsInFlight) {
        return new ReconcileSettings(Duration.ofMinutes(5), Duration.ofMinutes(30), MOST, Duration.ofSeconds(30),
                MARGIN, Duration.ofMillis(1), Duration.ofMillis(1), readsInFlight, PER_RUN, MAX_PER_RUN,
                Duration.ofHours(24), Duration.ofSeconds(60));
    }

    private static UnconfirmedRow row(final int number) {
        return new UnconfirmedRow(BULK, null, UUID.fromString("a0000000-0000-4000-8000-%012d".formatted(number)), 3,
                Step.SHARE_SENT, 1, 2, Set.of(), List.of(), true, null, Park.NONE, null, null,
                LOCKED_AT, LOCKED_AT, SUBMITTER, LocalDate.parse("2026-12-01"), 1, false, true, false, false);
    }

    /** Row {@code number} with the park given. */
    private static UnconfirmedRow parked(final int number, final Park park) {
        return new UnconfirmedRow(BULK, null, UUID.fromString("a0000000-0000-4000-8000-%012d".formatted(number)), 3,
                Step.SHARE_SENT, 1, 2, Set.of(), List.of(), true, null, park, null, null,
                LOCKED_AT, LOCKED_AT, SUBMITTER, LocalDate.parse("2026-12-01"), 1, false, true, false, false);
    }

    private static List<UnconfirmedRow> rows(final int count) {
        final List<UnconfirmedRow> rows = new ArrayList<>();
        for (int number = 1; number <= count; number++) {
            rows.add(row(number));
        }
        return rows;
    }

    private static GiveUpCheckRow check(final int number) {
        return new GiveUpCheckRow(BULK, null, UUID.fromString("e0000000-0000-4000-8000-%012d".formatted(number)), 5,
                Step.SHARE_SENT, 1, Set.of(), null, null, LOCKED_AT, LOCKED_AT, SUBMITTER,
                LocalDate.parse("2026-12-01"), 1, false);
    }

    private static TakenSlot slot(final int token, final boolean recorded) {
        return new TakenSlot(token, UUID.randomUUID(), BULK, LOCKED_AT, recorded);
    }

    private RunCounts finished(final RunOutcome outcome) {
        final ArgumentCaptor<RunCounts> counts = ArgumentCaptor.forClass(RunCounts.class);
        verify(observer, times(1)).runFinished(any(), eq(outcome), any(), any(), counts.capture());
        verify(observer, times(1)).runFinished(any(), any(), any(), any(), any());
        return counts.getValue();
    }

    /** The run id, start and end {@code runFinished} was given, once, with the outcome. */
    private List<Object> finishedWith(final RunOutcome outcome) {
        final ArgumentCaptor<UUID> runId = ArgumentCaptor.forClass(UUID.class);
        final ArgumentCaptor<Instant> start = ArgumentCaptor.forClass(Instant.class);
        final ArgumentCaptor<Instant> end = ArgumentCaptor.forClass(Instant.class);
        verify(observer, times(1)).runFinished(runId.capture(), eq(outcome), start.capture(), end.capture(), any());
        return List.of(runId.getValue(), start.getValue(), end.getValue());
    }

    private static RunCounts counts(final int carriedForward, final int slotsFreed, final int readsFailed,
                                    final int readsRefused) {
        return new RunCounts(Map.of(), 0, 0, 0, 0, 0, 0, 0, 0, carriedForward, slotsFreed, readsFailed, readsRefused);
    }

    /** A reader answering with the given function, counting reads and the most at once. */
    private static final class CountingReader implements HearingRecordReader {

        private final Function<HearingReadKey, ReadOutcome> answer;
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger most = new AtomicInteger();
        private final List<UUID> read = Collections.synchronizedList(new ArrayList<>());

        private CountingReader(final Function<HearingReadKey, ReadOutcome> answer) {
            this.answer = answer;
        }

        @Override
        public ReadOutcome readShare(final HearingReadKey row) {
            final int now = active.incrementAndGet();
            most.accumulateAndGet(now, Math::max);
            try {
                read.add(row.hearingId());
                return answer.apply(row);
            } finally {
                active.decrementAndGet();
            }
        }

        @Override
        public ReadOutcome readDraft(final HearingReadKey row) {
            throw new AssertionError("no draft read in this run");
        }
    }

    /** Throws the given failure, checked or not, from a reader that declares none. */
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> ReadOutcome thrown(final Throwable failure) throws E {
        throw (E) failure;
    }

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            latch.await(300, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitQuietly(final CountDownLatch latch, final Duration patience) {
        try {
            latch.await(patience.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Returns once the run's thread is waiting on a read (or after 5 s), so a read's end meets the wait. */
    private static void awaitWaiting(final Thread runThread) {
        final long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (runThread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() - until < 0) {
            Thread.onSpinWait();
        }
    }

    /**
     * Runs the block with a Logback turbo filter that throws the failure given from the run line ({@code job run
     * finished}), as a failing filter on the logging path would, and removes the filter after.
     */
    private static <T> T withFailingRunLine(final Throwable failure, final Supplier<T> block) {
        final LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        final TurboFilter failing = new TurboFilter() {
            @Override
            public FilterReply decide(final Marker marker, final Logger logger, final Level level, final String format,
                                      final Object[] params, final Throwable thrown) {
                if (RUN_LINE.equals(format)) {
                    if (failure instanceof Error error) {
                        throw error;
                    }
                    throw (RuntimeException) failure;
                }
                return FilterReply.NEUTRAL;
            }
        };
        failing.start();
        context.addTurboFilter(failing);
        try {
            return block.get();
        } finally {
            context.getTurboFilterList().remove(failing);
        }
    }

    /** A read that never answers until the run's executor interrupts it. */
    private static ReadOutcome unanswered() {
        try {
            new CountDownLatch(1).await(10, TimeUnit.SECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return NO_LINES;
    }

    private static ReadOutcome byLastDigit(final HearingReadKey row) {
        return switch (row.hearingId().toString().charAt(35)) {
            case '1' -> new ReadOutcome.Failed("status=503");
            case '2' -> new ReadOutcome.Refused(403);
            default -> NO_LINES;
        };
    }

    // ---------------------------------------------------------------- passes

    @Test
    @DisplayName("Passes in order: orphaned slots, reserved checks, UNCONFIRMED rows, further checks")
    void a_run_should_make_its_passes_in_order() {
        final TakenSlot orphan = slot(3, false);
        final TakenSlot live = slot(2, true);
        final UnconfirmedRow only = row(1);
        when(store.takenSlots()).thenReturn(List.of(live, orphan));
        when(store.freeOrphan(lease, orphan)).thenReturn(true);
        when(store.giveUpChecks(LOCKED_AT, PER_RUN)).thenReturn(List.of(check(1)));
        when(store.unconfirmed()).thenReturn(List.of(only));
        when(store.giveUpChecks(LOCKED_AT, MAX_PER_RUN)).thenReturn(List.of(check(1), check(2)));
        when(reader.readShare(any())).thenReturn(NO_LINES);
        when(store.recordCheck(any(), any(), any(), any())).thenReturn(true);

        final RunOutcome outcome = runner(reader, 3).run(lease);

        assertThat(outcome).isEqualTo(RunOutcome.COMPLETED);
        final InOrder order = inOrder(store, reader, decider);
        order.verify(store).takenSlots();
        order.verify(store).freeOrphan(lease, orphan);
        order.verify(store).giveUpChecks(LOCKED_AT, PER_RUN);
        order.verify(reader).readShare(check(1));
        order.verify(decider).check(check(1), NO_LINES);
        order.verify(store).unconfirmed();
        order.verify(reader).readShare(only);
        order.verify(decider).decide(only, NO_LINES);
        order.verify(store).giveUpChecks(LOCKED_AT, MAX_PER_RUN);
        order.verify(reader).readShare(check(2));
        order.verify(decider).check(check(2), NO_LINES);
        verify(store, never()).freeOrphan(lease, live);
        verify(reader, times(1)).readShare(check(1));
        assertThat(finished(RunOutcome.COMPLETED)).as("one slot freed; each check read once, none carried forward")
                .isEqualTo(new RunCounts(Map.of(), 0, 0, 0, 0, 2, 0, 0, 0, 0, 1, 0, 0));
    }

    @Test
    @DisplayName("Read outcomes are counted, each row read once and decided on the run's thread")
    void each_row_should_be_read_once_and_its_outcome_counted() {
        final List<UnconfirmedRow> rows = rows(3);
        when(store.unconfirmed()).thenReturn(rows);
        final List<Thread> readOn = Collections.synchronizedList(new ArrayList<>());
        final List<Thread> decidedOn = Collections.synchronizedList(new ArrayList<>());
        final CountingReader counting = new CountingReader(row -> {
            readOn.add(Thread.currentThread());
            return byLastDigit(row);
        });
        when(decider.decide(any(), any())).thenAnswer(call -> {
            decidedOn.add(Thread.currentThread());
            return new RowDecision.Unchanged();
        });

        runner(counting, 3).run(lease);

        assertThat(counting.read).as("each row read once").containsExactlyInAnyOrderElementsOf(
                rows.stream().map(UnconfirmedRow::hearingId).toList());
        assertThat(decidedOn).as("every decision on the run's thread").hasSize(3)
                .allMatch(Thread.currentThread()::equals);
        assertThat(readOn).as("no read on the run's thread").hasSize(3)
                .noneMatch(Thread.currentThread()::equals);
        assertThat(readOn).as("every read on the run's named read pool")
                .allSatisfy(thread -> assertThat(thread.getName()).startsWith("reconcile-read-"));
        verify(decider).decide(rows.get(0), new ReadOutcome.Failed("status=503"));
        verify(decider).decide(rows.get(1), new ReadOutcome.Refused(403));
        verify(decider).decide(rows.get(2), NO_LINES);
        assertThat(finished(RunOutcome.COMPLETED)).isEqualTo(counts(0, 0, 1, 1));
    }

    @Test
    @DisplayName("FR-012: a refused read of a row parked ALL_TARGETS_SHARED_PENDING is counted as a failed read; "
            + "on any other park, as refused")
    void a_refused_read_on_all_targets_shared_pending_should_be_counted_as_failed() {
        final UnconfirmedRow allTargets = parked(1, Park.ALL_TARGETS_SHARED_PENDING);
        final UnconfirmedRow conflict = parked(2, Park.CONFLICT_PENDING);
        final UnconfirmedRow unparked = parked(3, Park.NONE);
        when(store.unconfirmed()).thenReturn(List.of(allTargets, conflict, unparked));
        when(reader.readShare(any())).thenReturn(new ReadOutcome.Refused(403));

        assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.COMPLETED);

        assertThat(finished(RunOutcome.COMPLETED)).as("one failed (the park), two refused")
                .isEqualTo(counts(0, 0, 1, 2));
    }

    @Test
    @DisplayName("At most readsInFlight reads at once")
    void at_most_reads_in_flight_reads_should_be_open_at_once() {
        when(store.unconfirmed()).thenReturn(rows(10));
        // The first reads wait together for a fourth: three are surely open at once, and a fourth, which the
        // cap forbids, would be seen open beside them; with none coming, the wait ends after 300 ms.
        final CountDownLatch four = new CountDownLatch(4);
        final CountingReader counting = new CountingReader(row -> {
            four.countDown();
            awaitQuietly(four);
            return NO_LINES;
        });

        runner(counting, 3).run(lease);

        assertThat(counting.read).as("every row read once").hasSize(10).doesNotHaveDuplicates();
        assertThat(counting.most.get()).as("the most reads at once").isEqualTo(3);
    }

    // ---------------------------------------------------------------- run id, start and end

    @Test
    @DisplayName("COMPLETED: runFinished gets the lease's run id, start = lockedAt, end = start + the monotonic elapsed time")
    void a_completed_run_should_finish_with_the_leases_run_id_and_its_database_start_and_monotonic_end() {
        final UnconfirmedRow only = row(1);
        when(store.unconfirmed()).thenReturn(List.of(only));
        when(reader.readShare(only)).thenAnswer(call -> {
            clock.addAndGet(Duration.ofSeconds(7).toNanos());
            return NO_LINES;
        });

        runner(reader, 1).run(lease);

        assertThat(finishedWith(RunOutcome.COMPLETED)).as("run id, start and end")
                .containsExactly(RUN_ID, LOCKED_AT, LOCKED_AT.plusSeconds(7));
    }

    @Test
    @DisplayName("CUT_OFF: runFinished gets the lease's run id, start = lockedAt, end = start + the monotonic elapsed time")
    void a_cut_off_run_should_finish_with_the_leases_run_id_and_its_database_start_and_monotonic_end() {
        final TakenSlot orphan = slot(3, false);
        when(store.takenSlots()).thenReturn(List.of(orphan));
        when(store.freeOrphan(lease, orphan)).thenAnswer(call -> {
            clock.addAndGet(Duration.ofMillis(3_250).toNanos());
            throw new RunCutOffException("LEASE_LOST");
        });

        runner(reader, 1).run(lease);

        assertThat(finishedWith(RunOutcome.CUT_OFF)).as("run id, start and end")
                .containsExactly(RUN_ID, LOCKED_AT, LOCKED_AT.plusMillis(3_250));
    }

    @Test
    @DisplayName("FAILED: runFinished gets the lease's run id, start = lockedAt, end = start + the monotonic elapsed time")
    void a_failed_run_should_finish_with_the_leases_run_id_and_its_database_start_and_monotonic_end() {
        final TakenSlot orphan = slot(3, false);
        when(store.takenSlots()).thenReturn(List.of(orphan));
        when(store.freeOrphan(lease, orphan)).thenAnswer(call -> {
            clock.addAndGet(Duration.ofSeconds(11).toNanos());
            throw new RunFailedException("23514");
        });

        runner(reader, 1).run(lease);

        assertThat(finishedWith(RunOutcome.FAILED)).as("run id, start and end")
                .containsExactly(RUN_ID, LOCKED_AT, LOCKED_AT.plusSeconds(11));
    }

    // ---------------------------------------------------------------- admission

    @Test
    @DisplayName("No read starts unless connect + read timeout fit before the cutoff: the rows are carried forward")
    void no_read_should_start_without_time_for_its_timeouts_before_the_cutoff() {
        clock.set(lease.cutoffNanos() - Duration.ofSeconds(11).toNanos());
        when(store.unconfirmed()).thenReturn(rows(2));

        assertThat(runner(reader, 3).run(lease)).isEqualTo(RunOutcome.COMPLETED);

        verify(reader, never()).readShare(any());
        verify(store, never()).giveUpChecks(LOCKED_AT, MAX_PER_RUN);
        assertThat(finished(RunOutcome.COMPLETED)).as("both rows carried forward").isEqualTo(counts(2, 0, 0, 0));
    }

    @Test
    @DisplayName("Reads stop once the time left no longer fits one: the rest is carried forward")
    void reads_should_stop_when_the_time_left_no_longer_fits_one() {
        when(store.unconfirmed()).thenReturn(rows(3));
        final CountingReader counting = new CountingReader(row -> {
            clock.addAndGet(Duration.ofSeconds(100).toNanos());
            return NO_LINES;
        });

        runner(counting, 1).run(lease);

        assertThat(counting.read).as("rows read before the time ran out").hasSize(2);
        assertThat(finished(RunOutcome.COMPLETED)).as("the third row carried forward").isEqualTo(counts(1, 0, 0, 0));
    }

    @Test
    @DisplayName("A read that returns after the cutoff is never acted on, and the run ends CUT_OFF")
    void a_read_returning_after_the_cutoff_should_never_be_acted_on() {
        when(store.unconfirmed()).thenReturn(rows(1));
        final CountingReader counting = new CountingReader(row -> {
            clock.set(lease.cutoffNanos() + 1);
            return NO_LINES;
        });

        runner(counting, 1).run(lease);

        verify(decider, never()).decide(any(), any());
        assertThat(finished(RunOutcome.CUT_OFF)).isEqualTo(counts(1, 0, 0, 0));
    }

    @Test
    @DisplayName("A reader that never returns: CUT_OFF once the cutoff passes, no wait past it, the open reads carried forward")
    void a_reader_that_never_returns_should_end_the_run_cut_off_at_the_cutoff() {
        clock.set(lease.cutoffNanos() - Duration.ofMillis(300).toNanos());
        when(store.unconfirmed()).thenReturn(rows(2));
        final CountingReader counting = new CountingReader(row -> unanswered());
        final ReconcileRunner runner = new ReconcileRunner(store, counting, decider, observer, shortReads(2), clock::get);

        final long started = System.nanoTime();
        final RunOutcome outcome = runner.run(lease);
        final Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(outcome).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);
        assertThat(took).as("no wait on a read past the cutoff").isLessThan(Duration.ofSeconds(5));
        verify(decider, never()).decide(any(), any());
        verify(store, never()).giveUpChecks(LOCKED_AT, MAX_PER_RUN);
        assertThat(finished(RunOutcome.CUT_OFF)).as("both abandoned reads carried forward").isEqualTo(counts(2, 0, 0, 0));
    }

    @Test
    @DisplayName("The cutoff passing between a read's admission and the wait for it: CUT_OFF at once, no wait for the read")
    void the_cutoff_passing_before_the_wait_for_a_read_should_end_the_run_cut_off() {
        when(store.unconfirmed()).thenReturn(rows(1));
        final Thread runThread = Thread.currentThread();
        final AtomicBoolean workerStarted = new AtomicBoolean();
        // The run's thread sees time left until the read's worker has started, and the cutoff passed from then on;
        // the read answers only when interrupted or after 10 s, so only the wait's own cutoff check ends the run soon.
        final ReconcileRunner runner = new ReconcileRunner(store, new CountingReader(row -> unanswered()), decider,
                observer, settings(1), () -> {
                    if (!runThread.equals(Thread.currentThread())) {
                        workerStarted.set(true);
                    }
                    return workerStarted.get() && runThread.equals(Thread.currentThread())
                            ? lease.cutoffNanos() + 1 : clock.get();
                });

        final long started = System.nanoTime();
        final RunOutcome outcome = runner.run(lease);
        final Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(outcome).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);
        assertThat(took).as("no wait on the read once the cutoff has passed").isLessThan(Duration.ofSeconds(5));
        verify(decider, never()).decide(any(), any());
        assertThat(finished(RunOutcome.CUT_OFF)).as("the read carried forward").isEqualTo(counts(1, 0, 0, 0));
    }

    @Test
    @DisplayName("A run ending with a read still open interrupts it: the read pool is shut down now, not drained")
    void a_run_ending_with_a_read_open_should_interrupt_it() throws InterruptedException {
        clock.set(lease.cutoffNanos() - Duration.ofMillis(300).toNanos());
        when(store.unconfirmed()).thenReturn(rows(1));
        final CountDownLatch interrupted = new CountDownLatch(1);
        final CountingReader counting = new CountingReader(row -> {
            try {
                new CountDownLatch(1).await(10, TimeUnit.SECONDS);
            } catch (final InterruptedException stopped) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return NO_LINES;
        });
        final ReconcileRunner runner = new ReconcileRunner(store, counting, decider, observer, shortReads(1), clock::get);

        assertThat(runner.run(lease)).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);

        assertThat(interrupted.await(5, TimeUnit.SECONDS)).as("the open read interrupted as the run ended").isTrue();
    }

    @Test
    @DisplayName("A failed read that returns after the cutoff is counted only as carried forward, not as failed")
    void a_failed_read_returning_after_the_cutoff_should_be_counted_only_as_carried_forward() {
        assertThat(lateRead(new ReadOutcome.Failed("status=503"))).as("the late read counted only as carried forward")
                .isEqualTo(counts(1, 0, 0, 0));
    }

    @Test
    @DisplayName("A refused read that returns after the cutoff is counted only as carried forward, not as refused")
    void a_refused_read_returning_after_the_cutoff_should_be_counted_only_as_carried_forward() {
        assertThat(lateRead(new ReadOutcome.Refused(403))).as("the late read counted only as carried forward")
                .isEqualTo(counts(1, 0, 0, 0));
    }

    /** One read answering the given outcome after the cutoff, while the run's thread waits on it: the run's counts. */
    private RunCounts lateRead(final ReadOutcome answer) {
        when(store.unconfirmed()).thenReturn(rows(1));
        final Thread runThread = Thread.currentThread();
        final CountingReader counting = new CountingReader(row -> {
            awaitWaiting(runThread);
            clock.set(lease.cutoffNanos() + 1);
            return answer;
        });

        assertThat(runner(counting, 1).run(lease)).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);

        verify(decider, never()).decide(any(), any());
        return finished(RunOutcome.CUT_OFF);
    }

    @Test
    @DisplayName("Reads that come back only after the cutoff: CUT_OFF, not COMPLETED; no later row read")
    void reads_coming_back_after_the_cutoff_should_end_the_run_cut_off() {
        final List<UnconfirmedRow> rows = rows(3);
        when(store.unconfirmed()).thenReturn(rows);
        final CountingReader counting = new CountingReader(row -> {
            if (row.equals(rows.get(1))) {
                clock.set(lease.cutoffNanos() + 1);
            }
            return NO_LINES;
        });

        assertThat(runner(counting, 1).run(lease)).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);

        assertThat(counting.read).as("rows read").containsExactly(rows.get(0).hearingId(), rows.get(1).hearingId());
        verify(decider).decide(rows.get(0), NO_LINES);
        verify(decider, times(1)).decide(any(), any());
        assertThat(finished(RunOutcome.CUT_OFF)).as("the late read's row and the unread one carried forward")
                .isEqualTo(counts(2, 0, 0, 0));
    }

    @Test
    @DisplayName("A read admitted before the cutoff whose worker starts after it never calls the reader: CUT_OFF")
    void a_read_whose_worker_starts_after_the_cutoff_should_never_call_the_reader() {
        when(store.unconfirmed()).thenReturn(rows(2));
        final CountingReader counting = new CountingReader(row -> NO_LINES);
        final Thread runThread = Thread.currentThread();
        // The run's thread sees time left; a worker, starting later, sees the cutoff passed.
        final ReconcileRunner runner = new ReconcileRunner(store, counting, decider, observer, settings(2),
                () -> runThread.equals(Thread.currentThread()) ? clock.get() : lease.cutoffNanos() + 1);

        runner.run(lease);

        assertThat(counting.read).as("rows read by a worker starting after the cutoff").isEmpty();
        verify(decider, never()).decide(any(), any());
        verify(store, never()).giveUpChecks(LOCKED_AT, MAX_PER_RUN);
        assertThat(finished(RunOutcome.CUT_OFF)).as("both rows carried forward").isEqualTo(counts(2, 0, 0, 0));
    }

    @Test
    @DisplayName("The orphaned slots' query returning after the cutoff: CUT_OFF, no slot freed, the slots carried forward")
    void the_slots_query_returning_after_the_cutoff_should_end_the_run_cut_off() {
        when(store.takenSlots()).thenAnswer(call -> {
            clock.set(lease.cutoffNanos() + 1);
            return List.of(slot(3, false), slot(4, false));
        });

        assertThat(runner(reader, 1).run(lease)).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);

        verify(store, never()).freeOrphan(any(), any());
        verify(store, never()).unconfirmed();
        assertThat(finished(RunOutcome.CUT_OFF)).as("both slots carried forward").isEqualTo(counts(2, 0, 0, 0));
    }

    @Test
    @DisplayName("The reserved checks' query returning after the cutoff: CUT_OFF, the rows never loaded")
    void the_reserved_checks_query_returning_after_the_cutoff_should_end_the_run_cut_off() {
        when(store.giveUpChecks(LOCKED_AT, PER_RUN)).thenAnswer(call -> {
            clock.set(lease.cutoffNanos() + 1);
            return List.of(check(1));
        });

        assertThat(runner(reader, 1).run(lease)).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);

        verify(store, never()).unconfirmed();
        assertThat(finished(RunOutcome.CUT_OFF)).as("the check carried forward").isEqualTo(counts(1, 0, 0, 0));
    }

    @Test
    @DisplayName("The UNCONFIRMED rows' query returning after the cutoff: CUT_OFF, no read, the rows carried forward")
    void the_unconfirmed_query_returning_after_the_cutoff_should_end_the_run_cut_off() {
        when(store.unconfirmed()).thenAnswer(call -> {
            clock.set(lease.cutoffNanos() + 1);
            return rows(2);
        });

        assertThat(runner(reader, 1).run(lease)).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);

        verify(reader, never()).readShare(any());
        verify(store, never()).giveUpChecks(LOCKED_AT, MAX_PER_RUN);
        assertThat(finished(RunOutcome.CUT_OFF)).as("both rows carried forward").isEqualTo(counts(2, 0, 0, 0));
    }

    @Test
    @DisplayName("The further checks' query returning after the cutoff: CUT_OFF, the checks carried forward")
    void the_further_checks_query_returning_after_the_cutoff_should_end_the_run_cut_off() {
        when(store.giveUpChecks(LOCKED_AT, PER_RUN)).thenReturn(List.of());
        when(store.giveUpChecks(LOCKED_AT, MAX_PER_RUN)).thenAnswer(call -> {
            clock.set(lease.cutoffNanos() + 1);
            return List.of(check(1), check(2));
        });

        assertThat(runner(reader, 1).run(lease)).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);

        assertThat(finished(RunOutcome.CUT_OFF)).as("both checks carried forward").isEqualTo(counts(2, 0, 0, 0));
    }

    @Test
    @DisplayName("A decision whose write has not landed yet leaves the row for the next run")
    void a_decision_with_no_write_yet_should_leave_the_row_and_carry_it_forward() {
        final UnconfirmedRow only = row(1);
        when(store.unconfirmed()).thenReturn(List.of(only));
        when(reader.readShare(only)).thenReturn(NO_LINES);
        when(decider.decide(only, NO_LINES)).thenReturn(new RowDecision.Resume(Step.DRAFT_SAVED));

        runner(reader, 1).run(lease);

        verify(store, never()).settle(any(), any(), any());
        assertThat(finished(RunOutcome.COMPLETED)).isEqualTo(counts(1, 0, 0, 0));
    }

    // ---------------------------------------------------------------- settling (FR-013, FR-014)

    @Test
    @DisplayName("Each settling decision is written through the store and counted by the status written")
    void settling_decisions_should_be_written_and_counted_by_status() {
        final List<UnconfirmedRow> rows = rows(4);
        when(store.unconfirmed()).thenReturn(rows);
        when(reader.readShare(any())).thenReturn(NO_LINES);
        final List<RowDecision> decisions = List.of(
                new RowDecision.Settle(ReconcileStatus.SUCCESS, SUBMITTER, LOCKED_AT),
                new RowDecision.Settle(ReconcileStatus.SHARED_ELSEWHERE, null, null),
                new RowDecision.Conflict(),
                new RowDecision.NotEligible(ReconcileFailureCode.NOT_PERMITTED));
        for (int index = 0; index < rows.size(); index++) {
            when(decider.decide(rows.get(index), NO_LINES)).thenReturn(decisions.get(index));
            when(store.settle(lease, rows.get(index), decisions.get(index))).thenReturn(true);
        }

        assertThat(runner(reader, 2).run(lease)).isEqualTo(RunOutcome.COMPLETED);

        final InOrder order = inOrder(store);
        for (int index = 0; index < rows.size(); index++) {
            order.verify(store).settle(lease, rows.get(index), decisions.get(index));
        }
        final RunCounts counts = finished(RunOutcome.COMPLETED);
        assertThat(counts.settledByStatus()).containsExactly(Map.entry("CONFLICT", 1), Map.entry("NOT_ELIGIBLE", 1),
                Map.entry("SHARED_ELSEWHERE", 1), Map.entry("SUCCESS", 1));
        assertThat(counts).isEqualTo(new RunCounts(Map.of("CONFLICT", 1, "NOT_ELIGIBLE", 1, "SHARED_ELSEWHERE", 1,
                "SUCCESS", 1), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
    }

    @Test
    @DisplayName("A settling write lost to another writer leaves the row for the next run, carried forward")
    void a_lost_settling_write_should_carry_the_row_forward() {
        final UnconfirmedRow only = row(1);
        final RowDecision conflict = new RowDecision.Conflict();
        when(store.unconfirmed()).thenReturn(List.of(only));
        when(reader.readShare(only)).thenReturn(NO_LINES);
        when(decider.decide(only, NO_LINES)).thenReturn(conflict);
        when(store.settle(lease, only, conflict)).thenReturn(false);

        assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.COMPLETED);

        verify(store).settle(lease, only, conflict);
        assertThat(finished(RunOutcome.COMPLETED)).isEqualTo(counts(1, 0, 0, 0));
    }

    @Test
    @DisplayName("No settling write for an unchanged row")
    void an_unchanged_row_should_not_be_written() {
        when(store.unconfirmed()).thenReturn(rows(2));
        when(reader.readShare(any())).thenReturn(NO_LINES);

        assertThat(runner(reader, 2).run(lease)).isEqualTo(RunOutcome.COMPLETED);

        verify(store, never()).settle(any(), any(), any());
        assertThat(finished(RunOutcome.COMPLETED)).isEqualTo(counts(0, 0, 0, 0));
    }

    @Test
    @DisplayName("A settling write cut off stops the run as CUT_OFF: that row and the rest carried forward")
    void a_settling_write_cut_off_should_stop_the_run_as_cut_off() {
        final List<UnconfirmedRow> rows = rows(2);
        final RowDecision conflict = new RowDecision.Conflict();
        when(store.unconfirmed()).thenReturn(rows);
        when(reader.readShare(any())).thenReturn(NO_LINES);
        when(decider.decide(rows.get(0), NO_LINES)).thenReturn(conflict);
        when(store.settle(lease, rows.get(0), conflict)).thenThrow(new RunCutOffException("COMMIT_REFUSED"));

        assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.CUT_OFF);

        verify(store, times(1)).settle(any(), any(), any());
        verify(decider, never()).decide(eq(rows.get(1)), any());
        assertThat(finished(RunOutcome.CUT_OFF)).isEqualTo(counts(2, 0, 0, 0));
    }

    @Test
    @DisplayName("A settling write failed stops the run as FAILED: that row and the rest carried forward")
    void a_settling_write_failed_should_stop_the_run_as_failed() {
        final List<UnconfirmedRow> rows = rows(2);
        final RowDecision notEligible = new RowDecision.NotEligible(ReconcileFailureCode.NOT_PERMITTED);
        when(store.unconfirmed()).thenReturn(rows);
        when(reader.readShare(any())).thenReturn(new ReadOutcome.Refused(403));
        when(decider.decide(rows.get(0), new ReadOutcome.Refused(403))).thenReturn(notEligible);
        when(store.settle(lease, rows.get(0), notEligible)).thenThrow(new RunFailedException("23514"));

        assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.FAILED);

        verify(store, times(1)).settle(any(), any(), any());
        assertThat(finished(RunOutcome.FAILED)).isEqualTo(counts(2, 0, 0, 1));
    }

    @Test
    @DisplayName("A row whose batch template gives no line count: left unchanged, not decided, and counted")
    void a_row_with_no_template_line_count_should_be_left_unchanged_and_counted() {
        final UnconfirmedRow usual = row(1);
        final UnconfirmedRow odd = new UnconfirmedRow(BULK, null, UUID.fromString("a0000000-0000-4000-8000-000000000002"),
                3, Step.SHARE_SENT, 1, 2, Set.of(), List.of(), true, null, Park.NONE, null, null,
                LOCKED_AT, LOCKED_AT, SUBMITTER, LocalDate.parse("2026-12-01"), null, false, true, false, false);
        when(store.unconfirmed()).thenReturn(List.of(usual, odd));
        when(reader.readShare(any())).thenReturn(NO_LINES);

        assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.COMPLETED);

        verify(decider).decide(usual, NO_LINES);
        verify(decider, never()).decide(eq(odd), any());
        assertThat(finished(RunOutcome.COMPLETED)).as("the row with no line count carried forward")
                .isEqualTo(counts(1, 0, 0, 0));
    }

    @Test
    @DisplayName("A row whose batch template gives no line count: one ERROR line naming its batch reference and the column")
    void a_row_with_no_template_line_count_should_write_one_error_line_naming_its_batch() {
        final UUID reference = UUID.fromString("c0000000-0000-4000-8000-000000000901");
        final UnconfirmedRow odd = new UnconfirmedRow(BULK, reference, UUID.fromString("a0000000-0000-4000-8000-000000000002"),
                3, Step.SHARE_SENT, 1, 2, Set.of(), List.of(), true, null, Park.NONE, null, null,
                LOCKED_AT, LOCKED_AT, SUBMITTER, LocalDate.parse("2026-12-01"), null, false, true, false, false);
        when(store.unconfirmed()).thenReturn(List.of(row(1), odd));
        when(reader.readShare(any())).thenReturn(NO_LINES);
        final List<ILoggingEvent> events;
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            runner(reader, 1).run(lease);
            events = capture.quietEvents();
        }

        assertThat(events.stream().filter(event -> event.getLevel() == Level.ERROR).toList())
                .as("one ERROR line for the row with no line count").singleElement()
                .satisfies(event -> assertThat(event.getFormattedMessage()).isEqualTo(
                        "Reconcile row left unchanged: the stored batch template is not a JSON array: batch="
                                + reference + ", column=bulk_resulting.template"));
    }

    // ---------------------------------------------------------------- how a run ends

    @Test
    @DisplayName("A fenced change cut off stops the run as CUT_OFF; the rest is carried forward")
    void a_change_cut_off_should_stop_the_run_as_cut_off() {
        final TakenSlot first = slot(3, false);
        final TakenSlot second = slot(4, false);
        when(store.takenSlots()).thenReturn(List.of(first, second));
        when(store.freeOrphan(lease, first)).thenThrow(new RunCutOffException("LEASE_LOST"));

        assertThat(runner(reader, 3).run(lease)).isEqualTo(RunOutcome.CUT_OFF);

        verify(store, never()).freeOrphan(lease, second);
        verify(store, never()).unconfirmed();
        assertThat(finished(RunOutcome.CUT_OFF)).as("both slots carried forward").isEqualTo(counts(2, 0, 0, 0));
    }

    @Test
    @DisplayName("A fenced change failed stops the run as FAILED")
    void a_change_failed_should_stop_the_run_as_failed() {
        when(store.takenSlots()).thenReturn(List.of(slot(3, false)));
        when(store.freeOrphan(any(), any())).thenThrow(new RunFailedException("23514"));

        assertThat(runner(reader, 3).run(lease)).isEqualTo(RunOutcome.FAILED);

        verify(store, never()).unconfirmed();
        assertThat(finished(RunOutcome.FAILED)).isEqualTo(counts(1, 0, 0, 0));
    }

    @Test
    @DisplayName("Any other failure: runFinished(FAILED) once, and the failure is thrown on")
    void any_other_failure_should_finish_the_run_as_failed_and_be_thrown() {
        when(store.unconfirmed()).thenThrow(new IllegalStateException("synthetic"));

        assertThatThrownBy(() -> runner(reader, 3).run(lease)).isInstanceOf(IllegalStateException.class)
                .hasMessage("synthetic");

        assertThat(finished(RunOutcome.FAILED)).isEqualTo(counts(0, 0, 0, 0));
    }

    @Test
    @DisplayName("The run line failing to write: runFinished is still called once, and the line's failure is "
            + "thrown on")
    void a_run_line_that_throws_should_still_call_run_finished() {
        final IllegalStateException lineFailed = new IllegalStateException("synthetic line failure");

        final Throwable thrown = withFailingRunLine(lineFailed, () -> catchThrowable(() -> runner(reader, 3).run(lease)));

        assertThat(thrown).as("the line's failure thrown on").isSameAs(lineFailed);
        assertThat(finished(RunOutcome.COMPLETED)).isEqualTo(counts(0, 0, 0, 0));
    }

    @Test
    @DisplayName("A run failing and its run line failing too: the run's failure stays the one thrown, the line's "
            + "added to it as suppressed, and runFinished is called once")
    void a_run_line_that_throws_should_not_hide_the_runs_own_failure() {
        final IllegalStateException lineFailed = new IllegalStateException("synthetic line failure");
        when(store.unconfirmed()).thenThrow(new IllegalStateException("synthetic"));

        final Throwable thrown = withFailingRunLine(lineFailed, () -> catchThrowable(() -> runner(reader, 3).run(lease)));

        assertThat(thrown).as("the run's own failure").hasMessage("synthetic");
        assertThat(thrown.getSuppressed()).as("the line's failure added as suppressed").containsExactly(lineFailed);
        assertThat(finished(RunOutcome.FAILED)).isEqualTo(counts(0, 0, 0, 0));
    }

    @Test
    @DisplayName("A run failing and its run line failing with an Error: the run's failure stays the one thrown, "
            + "the Error added to it as suppressed, and runFinished is called once")
    void a_run_line_error_should_not_hide_the_runs_own_failure() {
        final LinkageError lineFailed = new LinkageError("synthetic line error");
        when(store.unconfirmed()).thenThrow(new IllegalStateException("synthetic"));

        final Throwable thrown = withFailingRunLine(lineFailed, () -> catchThrowable(() -> runner(reader, 3).run(lease)));

        assertThat(thrown).as("the run's own failure").hasMessage("synthetic");
        assertThat(thrown.getSuppressed()).as("the line's Error added as suppressed").containsExactly(lineFailed);
        assertThat(finished(RunOutcome.FAILED)).isEqualTo(counts(0, 0, 0, 0));
    }

    @Test
    @DisplayName("A run failing and runFinished failing too: the run's failure stays the one thrown, the observer's "
            + "added to it as suppressed")
    void a_run_finished_that_throws_should_not_hide_the_runs_own_failure() {
        final IllegalStateException observerFailed = new IllegalStateException("synthetic observer failure");
        when(store.unconfirmed()).thenThrow(new IllegalStateException("synthetic"));
        doThrow(observerFailed).when(observer).runFinished(any(), any(), any(), any(), any());

        final Throwable thrown = catchThrowable(() -> runner(reader, 3).run(lease));

        assertThat(thrown).as("the run's own failure").hasMessage("synthetic");
        assertThat(thrown.getSuppressed()).as("the observer's failure added as suppressed")
                .containsExactly(observerFailed);
    }

    @Test
    @DisplayName("A run line and runFinished both failing on a run that did not fail: the line's failure is thrown, "
            + "the observer's added to it as suppressed")
    void a_run_finished_that_throws_should_not_hide_the_lines_failure() {
        final IllegalStateException lineFailed = new IllegalStateException("synthetic line failure");
        final IllegalStateException observerFailed = new IllegalStateException("synthetic observer failure");
        doThrow(observerFailed).when(observer).runFinished(any(), any(), any(), any(), any());

        final Throwable thrown = withFailingRunLine(lineFailed, () -> catchThrowable(() -> runner(reader, 3).run(lease)));

        assertThat(thrown).as("the line's failure").isSameAs(lineFailed);
        assertThat(thrown.getSuppressed()).as("the observer's failure added as suppressed")
                .containsExactly(observerFailed);
    }

    @Test
    @DisplayName("The run line throwing the very failure already leaving the run: that failure is thrown once, "
            + "with nothing suppressed, and runFinished is called once")
    void a_run_line_throwing_the_runs_own_failure_should_throw_it_once() {
        final IllegalStateException failure = new IllegalStateException("synthetic");
        when(store.unconfirmed()).thenThrow(failure);

        final Throwable thrown = withFailingRunLine(failure, () -> catchThrowable(() -> runner(reader, 3).run(lease)));

        assertThat(thrown).as("the run's own failure").isSameAs(failure);
        assertThat(thrown.getSuppressed()).as("never suppressed into itself").isEmpty();
        assertThat(finished(RunOutcome.FAILED)).isEqualTo(counts(0, 0, 0, 0));
    }

    @Test
    @DisplayName("The run line and runFinished throwing the same failure on a run that did not fail: thrown once, "
            + "with nothing suppressed")
    void a_run_finished_throwing_the_lines_own_failure_should_throw_it_once() {
        final IllegalStateException failure = new IllegalStateException("synthetic");
        doThrow(failure).when(observer).runFinished(any(), any(), any(), any(), any());

        final Throwable thrown = withFailingRunLine(failure, () -> catchThrowable(() -> runner(reader, 3).run(lease)));

        assertThat(thrown).as("the line's failure").isSameAs(failure);
        assertThat(thrown.getSuppressed()).as("never suppressed into itself").isEmpty();
    }

    @Test
    @DisplayName("The classifier failing on a failure escaping the run: the run line carries 'unknown', the run's own "
            + "failure is thrown on with the classifier's added to it, and runFinished is called once")
    void a_failing_classifier_should_leave_unknown_and_throw_the_runs_own_failure() {
        final IllegalStateException failure = new IllegalStateException("synthetic");
        final IllegalArgumentException classifierFailed = new IllegalArgumentException("synthetic classifier");
        when(store.unconfirmed()).thenThrow(failure);
        final ReconcileRunner runner = new ReconcileRunner(store, reader, decider, observer, settings(3), clock::get,
                thrown -> {
                    throw classifierFailed;
                });
        final List<ILoggingEvent> events;
        final Throwable thrown;
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            thrown = catchThrowable(() -> runner.run(lease));
            events = capture.quietEvents();
        }

        assertThat(thrown).as("the run's own failure").isSameAs(failure);
        assertThat(thrown.getSuppressed()).as("the classifier's failure kept").containsExactly(classifierFailed);
        assertThat(events.stream().filter(event -> RUN_LINE.equals(event.getMessage())).toList()).singleElement()
                .satisfies(line -> assertThat(line.getMDCPropertyMap()).containsEntry("sqlState", "unknown"));
        assertThat(finished(RunOutcome.FAILED)).isEqualTo(counts(0, 0, 0, 0));
    }

    @Test
    @DisplayName("The run line throwing a different failure equal to the one leaving the run: added to it as "
            + "suppressed, as only the very same failure is held once")
    void a_run_line_throwing_an_equal_failure_should_be_suppressed() {
        final EqualToAll failure = new EqualToAll();
        final EqualToAll lineFailed = new EqualToAll();
        when(store.unconfirmed()).thenThrow(failure);

        final Throwable thrown = withFailingRunLine(lineFailed, () -> catchThrowable(() -> runner(reader, 3).run(lease)));

        assertThat(thrown).as("the run's own failure").isSameAs(failure);
        assertThat(thrown.getSuppressed()).as("the line's failure, equal but not the same, kept").hasSize(1)
                .allSatisfy(suppressed -> assertThat(suppressed).isSameAs(lineFailed));
    }

    @Test
    @DisplayName("A failure escaping the run outside a fenced change (a store query failing): the run line carries "
            + "the SQLSTATE the classifier finds, 'unknown' when it is not shaped as one, 'none' when there is none")
    void a_failed_query_should_carry_its_sqlstate_on_the_run_line() {
        when(store.unconfirmed()).thenThrow(new IllegalStateException("synthetic"));

        final List<String> states = List.of("08006", "not a state").stream()
                .map(state -> runLineFields(new ReconcileRunner(store, reader, decider, observer, settings(3),
                        clock::get, failure -> state)).get("sqlState"))
                .collect(Collectors.toCollection(ArrayList::new));
        states.add(runLineFields(new ReconcileRunner(store, reader, decider, observer, settings(3), clock::get,
                failure -> null)).get("sqlState"));

        assertThat(states).as("the query's SQLSTATE, bounded").containsExactly("08006", "unknown", "none");
    }

    @Test
    @DisplayName("A failed run's line carries its cause as one bounded field: the SQLSTATE the fence classified, "
            + "'unknown' when the failure carried none or one not shaped as a SQLSTATE, 'none' when the run failed "
            + "on anything else; a run that did not fail carries none")
    void a_failed_run_line_should_carry_the_sqlstate_the_fence_classified() {
        when(store.takenSlots()).thenReturn(List.of(slot(3, false)));
        when(store.freeOrphan(any(), any())).thenThrow(new RunFailedException("23514"), new RunFailedException(null),
                new RunFailedException("synthetic text, not a state"), new IllegalStateException("synthetic"))
                .thenReturn(true);

        final List<Map<String, String>> lines = new ArrayList<>();
        for (int run = 0; run < 5; run++) {
            lines.add(runLineFields());
        }

        assertThat(lines).extracting(fields -> fields.get("runResult"))
                .containsExactly("failed", "failed", "failed", "failed", "completed");
        assertThat(lines).extracting(fields -> fields.get("sqlState")).as("the cause of each failed run, bounded")
                .containsExactly("23514", "unknown", "unknown", "none", null);
    }

    @Test
    @DisplayName("An unexpected failure escaping the run: the run line is still written, once, WARN, runResult failed")
    void an_unexpected_failure_should_still_write_the_run_line() {
        when(store.unconfirmed()).thenThrow(new IllegalStateException("synthetic"));
        final List<ILoggingEvent> events;
        final Throwable thrown;
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            thrown = catchThrowable(() -> runner(reader, 3).run(lease));
            events = capture.quietEvents();
        }

        assertThat(thrown).as("the failure thrown on").hasMessage("synthetic");
        assertThat(events.stream().filter(event -> RUN_LINE.equals(event.getMessage())).toList())
                .as("one run line").singleElement().satisfies(line -> {
                    assertThat(line.getLevel()).isEqualTo(Level.WARN);
                    assertThat(line.getMDCPropertyMap()).containsEntry("runResult", "failed");
                });
    }

    @Test
    @DisplayName("An orphaned slot whose free answers false is not counted as freed")
    void an_orphan_whose_free_answers_false_should_not_be_counted_as_freed() {
        final TakenSlot lost = slot(3, false);
        final TakenSlot freed = slot(4, false);
        when(store.takenSlots()).thenReturn(List.of(lost, freed));
        when(store.freeOrphan(lease, lost)).thenReturn(false);
        when(store.freeOrphan(lease, freed)).thenReturn(true);

        assertThat(runner(reader, 3).run(lease)).isEqualTo(RunOutcome.COMPLETED);

        verify(store).freeOrphan(lease, lost);
        assertThat(finished(RunOutcome.COMPLETED).slotsFreed()).as("only the slot freed counted").isEqualTo(1);
    }

    @Test
    @DisplayName("An orphaned slot whose free is lost to another writer (or skipped, its lock held) is carried "
            + "forward, as a lost write is in every other pass")
    void an_orphan_whose_free_is_lost_should_be_carried_forward() {
        final TakenSlot lost = slot(3, false);
        final TakenSlot freed = slot(4, false);
        when(store.takenSlots()).thenReturn(List.of(lost, freed));
        when(store.freeOrphan(lease, lost)).thenReturn(false);
        when(store.freeOrphan(lease, freed)).thenReturn(true);

        assertThat(runner(reader, 3).run(lease)).isEqualTo(RunOutcome.COMPLETED);

        assertThat(finished(RunOutcome.COMPLETED)).as("one slot freed, the lost one carried forward")
                .isEqualTo(counts(1, 1, 0, 0));
    }

    /** A synthetic failure equal to every other of its kind, so only identity tells two apart. */
    private static final class EqualToAll extends RuntimeException {

        private static final long serialVersionUID = 1L;

        EqualToAll() {
            super("synthetic");
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof EqualToAll;
        }

        @Override
        public int hashCode() {
            return 1;
        }
    }

    /** One run's {@code job run finished} line: its MDC fields; a failure thrown on by the run is set aside. */
    private Map<String, String> runLineFields() {
        return runLineFields(runner(reader, 3));
    }

    /** The given runner's {@code job run finished} line for one run: its MDC fields; a failure thrown on is set aside. */
    private Map<String, String> runLineFields(final ReconcileRunner runner) {
        final List<ILoggingEvent> events;
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            catchThrowable(() -> runner.run(lease));
            events = capture.quietEvents();
        }
        return events.stream().filter(event -> RUN_LINE.equals(event.getMessage())).toList().getLast()
                .getMDCPropertyMap();
    }

    @Test
    @DisplayName("An orphaned slot's change throwing anything else: FAILED, the slots not freed carried forward")
    void an_orphan_change_throwing_anything_else_should_carry_the_slots_forward() {
        final TakenSlot first = slot(3, false);
        final TakenSlot second = slot(4, false);
        when(store.takenSlots()).thenReturn(List.of(first, second));
        when(store.freeOrphan(lease, first)).thenThrow(new IllegalStateException("synthetic"));

        assertThatThrownBy(() -> runner(reader, 3).run(lease)).isInstanceOf(IllegalStateException.class)
                .hasMessage("synthetic");

        verify(store, never()).freeOrphan(lease, second);
        verify(store, never()).unconfirmed();
        assertThat(finished(RunOutcome.FAILED)).as("both slots carried forward").isEqualTo(counts(2, 0, 0, 0));
    }

    @Test
    @DisplayName("A read that throws: FAILED once, no later row read or decided, the rest carried forward")
    void a_read_that_throws_should_finish_the_run_as_failed_and_carry_the_rest_forward() {
        final List<UnconfirmedRow> rows = rows(3);
        when(store.unconfirmed()).thenReturn(rows);
        final CountingReader counting = new CountingReader(row -> row.equals(rows.get(1))
                ? thrown(new IllegalStateException("synthetic")) : NO_LINES);

        assertThatThrownBy(() -> runner(counting, 1).run(lease)).isInstanceOf(IllegalStateException.class)
                .hasMessage("synthetic");

        assertThat(counting.read).as("no row read after the failure")
                .containsExactly(rows.get(0).hearingId(), rows.get(1).hearingId());
        verify(decider).decide(rows.get(0), NO_LINES);
        verify(decider, times(1)).decide(any(), any());
        verify(store, never()).giveUpChecks(LOCKED_AT, MAX_PER_RUN);
        assertThat(finished(RunOutcome.FAILED)).as("the failed read's row and the unread one carried forward")
                .isEqualTo(counts(2, 0, 0, 0));
    }

    @Test
    @DisplayName("A read that throws a checked failure: wrapped, FAILED once, the rest carried forward")
    void a_read_that_throws_a_checked_failure_should_be_wrapped_and_finish_the_run_as_failed() {
        final IOException failure = new IOException("synthetic");
        when(store.unconfirmed()).thenReturn(rows(2));
        final CountingReader counting = new CountingReader(row -> thrown(failure));

        assertThatThrownBy(() -> runner(counting, 1).run(lease)).isInstanceOf(IllegalStateException.class)
                .hasMessage("A reconcile read failed").hasCause(failure);

        assertThat(counting.read).as("no row read after the failure").hasSize(1);
        verify(decider, never()).decide(any(), any());
        assertThat(finished(RunOutcome.FAILED)).isEqualTo(counts(2, 0, 0, 0));
    }

    @Test
    @DisplayName("The run's thread interrupted while it waits for a read (the task scheduler closing): CUT_OFF once, the interrupt kept")
    void an_interrupted_wait_should_end_the_run_cut_off_and_keep_the_interrupt() {
        when(store.unconfirmed()).thenAnswer(call -> {
            Thread.currentThread().interrupt();
            return rows(2);
        });
        final CountingReader counting = new CountingReader(row -> unanswered());

        final Throwable failure = catchThrowable(() -> runner(counting, 3).run(lease));
        final boolean interrupted = Thread.interrupted();

        assertThat(failure).as("nothing thrown: the run was stopped, not failed").isNull();
        assertThat(interrupted).as("the interrupt kept").isTrue();
        verify(decider, never()).decide(any(), any());
        assertThat(finished(RunOutcome.CUT_OFF)).as("both open reads carried forward").isEqualTo(counts(2, 0, 0, 0));
    }

    @Test
    @DisplayName("A read that throws after the cutoff passed: CUT_OFF, not FAILED; nothing thrown")
    void a_read_throwing_after_the_cutoff_should_end_the_run_cut_off() {
        when(store.unconfirmed()).thenReturn(rows(1));
        final Thread runThread = Thread.currentThread();
        final CountingReader counting = new CountingReader(row -> {
            awaitWaiting(runThread);
            clock.set(lease.cutoffNanos() + 1);
            return thrown(new IllegalStateException("synthetic"));
        });

        final Throwable failure = catchThrowable(() -> runner(counting, 1).run(lease));

        assertThat(failure).as("nothing thrown: the read ended after the cutoff").isNull();
        verify(decider, never()).decide(any(), any());
        assertThat(finished(RunOutcome.CUT_OFF)).as("the read's row carried forward").isEqualTo(counts(1, 0, 0, 0));
    }

    @Test
    @DisplayName("A read that throws after the run was stopped: CUT_OFF, not FAILED; nothing thrown")
    void a_read_throwing_after_the_stop_should_end_the_run_cut_off() {
        when(store.unconfirmed()).thenReturn(rows(1));
        final Thread runThread = Thread.currentThread();
        final AtomicReference<ReconcileRunner> runner = new AtomicReference<>();
        final CountingReader counting = new CountingReader(row -> {
            awaitWaiting(runThread);
            runner.get().stop();
            return thrown(new IllegalStateException("synthetic"));
        });
        runner.set(runner(counting, 1));

        final Throwable failure = catchThrowable(() -> runner.get().run(lease));

        assertThat(failure).as("nothing thrown: the read ended after the stop").isNull();
        verify(decider, never()).decide(any(), any());
        assertThat(finished(RunOutcome.CUT_OFF)).as("the read's row carried forward").isEqualTo(counts(1, 0, 0, 0));
    }

    @Test
    @DisplayName("Stopped during an orphan's change: no later change starts; CUT_OFF, the rest carried forward")
    void a_run_stopped_during_an_orphans_change_should_start_no_later_change() {
        final TakenSlot first = slot(3, false);
        final TakenSlot second = slot(4, false);
        when(store.takenSlots()).thenReturn(List.of(first, second));
        final ReconcileRunner runner = runner(reader, 1);
        when(store.freeOrphan(lease, first)).thenAnswer(call -> {
            runner.stop();
            return true;
        });

        assertThat(runner.run(lease)).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);

        verify(store, never()).freeOrphan(lease, second);
        verify(store, never()).unconfirmed();
        assertThat(finished(RunOutcome.CUT_OFF)).as("the second slot carried forward").isEqualTo(counts(1, 1, 0, 0));
    }

    @Test
    @DisplayName("Stopped during a read: no new read and no change start; CUT_OFF, the rows carried forward")
    void a_run_stopped_during_a_read_should_start_no_new_read_or_change() {
        final List<UnconfirmedRow> rows = rows(3);
        when(store.unconfirmed()).thenReturn(rows);
        final AtomicReference<ReconcileRunner> runner = new AtomicReference<>();
        final CountingReader counting = new CountingReader(row -> {
            runner.get().stop();
            return NO_LINES;
        });
        runner.set(runner(counting, 1));

        assertThat(runner.get().run(lease)).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);

        assertThat(counting.read).as("rows read").containsExactly(rows.get(0).hearingId());
        verify(decider, never()).decide(any(), any());
        assertThat(finished(RunOutcome.CUT_OFF)).as("every row carried forward").isEqualTo(counts(3, 0, 0, 0));
    }

    @Test
    @DisplayName("Stopped while a read is still unanswered: the wait wakes, CUT_OFF well before the read timeout")
    void a_run_stopped_while_a_read_is_unanswered_should_end_cut_off_promptly() throws InterruptedException {
        when(store.unconfirmed()).thenReturn(rows(2));
        final CountDownLatch reading = new CountDownLatch(1);
        // The read answers only when interrupted or after 10 s, never because the run was asked to stop.
        final CountingReader counting = new CountingReader(row -> {
            reading.countDown();
            return unanswered();
        });
        final ReconcileRunner runner = runner(counting, 1);
        final Thread stopper = Thread.ofPlatform().start(() -> {
            awaitQuietly(reading, Duration.ofSeconds(5));
            runner.stop();
        });

        final long started = System.nanoTime();
        final RunOutcome outcome = runner.run(lease);
        final Duration took = Duration.ofNanos(System.nanoTime() - started);
        stopper.join();

        assertThat(took).as("the run ended soon after the stop, not when the read came back")
                .isLessThan(Duration.ofSeconds(5));
        assertThat(outcome).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);
        verify(decider, never()).decide(any(), any());
        assertThat(finished(RunOutcome.CUT_OFF)).as("the open read and the unread row carried forward")
                .isEqualTo(counts(2, 0, 0, 0));
    }

    @Test
    @DisplayName("A runner stopped before its run starts no pass: CUT_OFF, the store never asked")
    void a_stopped_runner_should_start_no_pass() {
        final ReconcileRunner runner = runner(reader, 1);
        runner.stop();

        assertThat(runner.run(lease)).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);

        verify(store, never()).takenSlots();
        verify(store, never()).unconfirmed();
        assertThat(finished(RunOutcome.CUT_OFF)).isEqualTo(counts(0, 0, 0, 0));
    }

    @Test
    @DisplayName("Stopped during the reserved checks: the UNCONFIRMED rows are never loaded; CUT_OFF")
    void a_run_stopped_during_the_reserved_checks_should_not_load_the_unconfirmed_rows() {
        final ReconcileRunner runner = runner(reader, 1);
        when(store.giveUpChecks(LOCKED_AT, PER_RUN)).thenAnswer(call -> {
            runner.stop();
            return List.of(check(1));
        });

        assertThat(runner.run(lease)).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);

        verify(store, never()).unconfirmed();
        verify(store, never()).giveUpChecks(LOCKED_AT, MAX_PER_RUN);
        assertThat(finished(RunOutcome.CUT_OFF)).as("the reserved check carried forward").isEqualTo(counts(1, 0, 0, 0));
    }

    @Test
    @DisplayName("Stopped during the last row's decision: the further checks never start; CUT_OFF")
    void a_run_stopped_during_its_last_decision_should_not_start_the_further_checks() {
        final UnconfirmedRow only = row(1);
        when(store.unconfirmed()).thenReturn(List.of(only));
        when(reader.readShare(only)).thenReturn(NO_LINES);
        final ReconcileRunner runner = runner(reader, 1);
        when(decider.decide(only, NO_LINES)).thenAnswer(call -> {
            runner.stop();
            return new RowDecision.Unchanged();
        });

        assertThat(runner.run(lease)).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);

        verify(store, never()).giveUpChecks(LOCKED_AT, MAX_PER_RUN);
        assertThat(finished(RunOutcome.CUT_OFF)).isEqualTo(counts(0, 0, 0, 0));
    }

    @Test
    @DisplayName("Stopped after a read is admitted and before its worker calls the reader: no read is made")
    void a_read_worker_should_not_call_the_reader_once_the_run_is_stopped() {
        when(store.unconfirmed()).thenReturn(rows(1));
        final CountingReader counting = new CountingReader(row -> NO_LINES);
        final Thread runThread = Thread.currentThread();
        final AtomicReference<ReconcileRunner> runner = new AtomicReference<>();
        // The worker's own admission check is where the stop arrives: the run's thread never sees it first.
        runner.set(new ReconcileRunner(store, counting, decider, observer, settings(1), () -> {
            if (!runThread.equals(Thread.currentThread())) {
                runner.get().stop();
            }
            return clock.get();
        }));

        assertThat(runner.get().run(lease)).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);

        assertThat(counting.read).as("rows read after the stop").isEmpty();
        verify(decider, never()).decide(any(), any());
        assertThat(finished(RunOutcome.CUT_OFF)).as("the row carried forward").isEqualTo(counts(1, 0, 0, 0));
    }

    @Test
    @DisplayName("An empty run completes, with runFinished once")
    void an_empty_run_should_complete() {
        assertThat(runner(reader, 3).run(lease)).isEqualTo(RunOutcome.COMPLETED);

        verify(store).giveUpChecks(LOCKED_AT, PER_RUN);
        verify(store).giveUpChecks(LOCKED_AT, MAX_PER_RUN);
        verify(store, never()).freeOrphan(any(), any());
        verify(reader, never()).readShare(any());
        assertThat(finished(RunOutcome.COMPLETED)).isEqualTo(counts(0, 0, 0, 0));
        verify(store, times(2)).giveUpChecks(eq(LOCKED_AT), anyInt());
    }

    // ---------------------------------------------------------------- resume and save resend (FR-016 to FR-017a)

    /**
     * The draft read of a resume or save-resend candidate and the writes of its resume or save resend (006
     * data-model.md, When each read is made, Resume and Save resend; FR-011, FR-016, FR-017, FR-017a).
     */
    @Nested
    @DisplayName("Resume and save resend (US4; FR-011, FR-016 to FR-017a)")
    class Resumes {

        private final ReadOutcome ownDraft = new ReadOutcome.DraftAnswer(new HearingDraft.Versioned(3));
        private final RowDecision.Resume resume = new RowDecision.Resume(Step.ATTENDANCE_SENT);

        @Test
        @DisplayName("A candidate's draft is read once, after its share read, and its decision made from both")
        void a_candidates_draft_should_be_read_once_after_its_share_read() {
            final UnconfirmedRow candidate = row(1);
            when(store.unconfirmed()).thenReturn(List.of(candidate));
            when(reader.readShare(candidate)).thenReturn(NO_LINES);
            when(decider.needsDraft(candidate, NO_LINES)).thenReturn(true);
            when(reader.readDraft(candidate)).thenReturn(ownDraft);
            when(decider.decide(candidate, NO_LINES, ownDraft)).thenReturn(resume);
            when(store.resume(lease, candidate, resume)).thenReturn(true);

            assertThat(runner(reader, 2).run(lease)).isEqualTo(RunOutcome.COMPLETED);

            final InOrder order = inOrder(reader, decider, store);
            order.verify(reader).readShare(candidate);
            order.verify(reader).readDraft(candidate);
            order.verify(decider).decide(candidate, NO_LINES, ownDraft);
            order.verify(store).resume(lease, candidate, resume);
            verify(reader, times(1)).readShare(any());
            verify(reader, times(1)).readDraft(any());
            verify(decider, never()).decide(any(), any());
            assertThat(finished(RunOutcome.COMPLETED)).isEqualTo(new RunCounts(Map.of(), 1, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    0, 0));
        }

        @Test
        @DisplayName("A row that is no candidate has no draft read: its share read alone decides it")
        void a_row_that_is_no_candidate_should_have_no_draft_read() {
            final List<UnconfirmedRow> rows = rows(3);
            when(store.unconfirmed()).thenReturn(rows);
            when(reader.readShare(any())).thenReturn(NO_LINES);
            when(decider.needsDraft(any(), any())).thenReturn(false);
            when(decider.needsDraft(rows.get(1), NO_LINES)).thenReturn(true);
            when(reader.readDraft(rows.get(1))).thenReturn(ownDraft);
            when(decider.decide(rows.get(1), NO_LINES, ownDraft)).thenReturn(new RowDecision.Unchanged());

            assertThat(runner(reader, 3).run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(reader, times(3)).readShare(any());
            verify(reader).readDraft(rows.get(1));
            verify(reader, never()).readDraft(rows.get(0));
            verify(reader, never()).readDraft(rows.get(2));
            verify(decider).decide(rows.get(0), NO_LINES);
            verify(decider).decide(rows.get(2), NO_LINES);
            verify(decider, never()).decide(rows.get(1), NO_LINES);
            verify(store, never()).resume(any(), any(), any());
            verify(store, never()).resendSave(any(), any());
            assertThat(finished(RunOutcome.COMPLETED)).isEqualTo(counts(0, 0, 0, 0));
        }

        @Test
        @DisplayName("A save resend is written through the store and counted as a save resent")
        void a_save_resend_should_be_written_and_counted() {
            final UnconfirmedRow candidate = row(1);
            when(store.unconfirmed()).thenReturn(List.of(candidate));
            when(reader.readShare(candidate)).thenReturn(NO_LINES);
            when(decider.needsDraft(candidate, NO_LINES)).thenReturn(true);
            when(reader.readDraft(candidate)).thenReturn(ownDraft);
            when(decider.decide(candidate, NO_LINES, ownDraft)).thenReturn(new RowDecision.SaveResend());
            when(store.resendSave(lease, candidate)).thenReturn(true);

            assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(store).resendSave(lease, candidate);
            verify(store, never()).resume(any(), any(), any());
            assertThat(finished(RunOutcome.COMPLETED)).isEqualTo(new RunCounts(Map.of(), 0, 1, 0, 0, 0, 0, 0, 0, 0, 0,
                    0, 0));
        }

        @Test
        @DisplayName("A resume or save resend lost to another writer is carried forward")
        void a_lost_resume_or_save_resend_should_be_carried_forward() {
            final List<UnconfirmedRow> rows = rows(2);
            when(store.unconfirmed()).thenReturn(rows);
            when(reader.readShare(any())).thenReturn(NO_LINES);
            when(decider.needsDraft(any(), any())).thenReturn(true);
            when(reader.readDraft(any())).thenReturn(ownDraft);
            when(decider.decide(rows.get(0), NO_LINES, ownDraft)).thenReturn(resume);
            when(decider.decide(rows.get(1), NO_LINES, ownDraft)).thenReturn(new RowDecision.SaveResend());

            assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(store).resume(lease, rows.get(0), resume);
            verify(store).resendSave(lease, rows.get(1));
            assertThat(finished(RunOutcome.COMPLETED)).isEqualTo(counts(2, 0, 0, 0));
        }

        @Test
        @DisplayName("A decision for no unconfirmed row's write (a check outcome) is written nowhere and carried forward")
        void a_decision_that_is_no_row_write_should_be_carried_forward_unwritten() {
            final UnconfirmedRow candidate = row(1);
            when(store.unconfirmed()).thenReturn(List.of(candidate));
            when(reader.readShare(candidate)).thenReturn(NO_LINES);
            when(decider.needsDraft(candidate, NO_LINES)).thenReturn(true);
            when(reader.readDraft(candidate)).thenReturn(ownDraft);
            when(decider.decide(candidate, NO_LINES, ownDraft))
                    .thenReturn(new RowDecision.CheckOutcome(GiveUpCheck.VERIFIED, null, null));

            assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(store, never()).settle(any(), any(), any());
            verify(store, never()).giveUp(any(), any(), any(), any());
            verify(store, never()).resume(any(), any(), any());
            verify(store, never()).resendSave(any(), any());
            assertThat(finished(RunOutcome.COMPLETED)).isEqualTo(counts(1, 0, 0, 0));
        }

        @Test
        @DisplayName("A resume cut off stops the run as CUT_OFF; a save resend failed stops it as FAILED")
        void a_resume_cut_off_or_a_save_resend_failed_should_stop_the_run() {
            final UnconfirmedRow candidate = row(1);
            when(store.unconfirmed()).thenReturn(List.of(candidate, row(2)));
            when(reader.readShare(any())).thenReturn(NO_LINES);
            when(decider.needsDraft(candidate, NO_LINES)).thenReturn(true);
            when(reader.readDraft(candidate)).thenReturn(ownDraft);
            when(decider.decide(candidate, NO_LINES, ownDraft)).thenReturn(resume);
            when(store.resume(lease, candidate, resume)).thenThrow(new RunCutOffException("COMMIT_REFUSED"));

            assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.CUT_OFF);
            assertThat(finished(RunOutcome.CUT_OFF)).isEqualTo(counts(2, 0, 0, 0));

            clearInvocations(observer);
            when(decider.decide(candidate, NO_LINES, ownDraft)).thenReturn(new RowDecision.SaveResend());
            when(store.resendSave(lease, candidate)).thenThrow(new RunFailedException("23514"));

            assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.FAILED);
            assertThat(finished(RunOutcome.FAILED)).isEqualTo(counts(2, 0, 0, 0));
        }

        @Test
        @DisplayName("A refused draft read is counted refused, a failed one failed, each before its decision")
        void a_refused_or_failed_draft_read_should_be_counted() {
            final List<UnconfirmedRow> rows = rows(2);
            final ReadOutcome refused = new ReadOutcome.Refused(403);
            final ReadOutcome failed = new ReadOutcome.Failed("status=503");
            final RowDecision notEligible = new RowDecision.NotEligible(ReconcileFailureCode.NOT_PERMITTED);
            when(store.unconfirmed()).thenReturn(rows);
            when(reader.readShare(any())).thenReturn(NO_LINES);
            when(decider.needsDraft(any(), any())).thenReturn(true);
            when(reader.readDraft(rows.get(0))).thenReturn(refused);
            when(reader.readDraft(rows.get(1))).thenReturn(failed);
            when(decider.decide(rows.get(0), NO_LINES, refused)).thenReturn(notEligible);
            when(decider.decide(rows.get(1), NO_LINES, failed)).thenReturn(new RowDecision.Unchanged());
            when(store.settle(lease, rows.get(0), notEligible)).thenReturn(true);

            assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.COMPLETED);

            assertThat(finished(RunOutcome.COMPLETED)).isEqualTo(new RunCounts(Map.of("NOT_ELIGIBLE", 1), 0, 0, 0, 0, 0,
                    0, 0, 0, 0, 0, 1, 1));
        }

        @Test
        @DisplayName("A draft read whose worker finds no time left is not made: the run ends CUT_OFF, the row carried "
                + "forward and not decided")
        void a_draft_read_with_no_time_left_should_end_the_run_cut_off() {
            final UnconfirmedRow candidate = row(1);
            when(store.unconfirmed()).thenReturn(List.of(candidate));
            when(decider.needsDraft(candidate, NO_LINES)).thenReturn(true);
            final CountingReader counting = new CountingReader(row -> {
                // Five seconds left: before the cutoff, but too little for a read's 2 s + 10 s timeouts.
                clock.set(lease.cutoffNanos() - Duration.ofSeconds(5).toNanos());
                return NO_LINES;
            });

            assertThat(runner(counting, 1).run(lease)).isEqualTo(RunOutcome.CUT_OFF);

            assertThat(counting.read).as("the share read made, no draft read").containsExactly(candidate.hearingId());
            verify(decider, never()).decide(any(), any());
            verify(decider, never()).decide(any(), any(), any());
            verify(store, never()).resume(any(), any(), any());
            assertThat(finished(RunOutcome.CUT_OFF)).isEqualTo(counts(1, 0, 0, 0));
        }

        @Test
        @DisplayName("Stopped during a candidate's share read: its draft read is not made; the run ends CUT_OFF, the row "
                + "carried forward")
        void a_draft_read_should_not_be_made_once_the_run_is_stopped() throws InterruptedException {
            final UnconfirmedRow candidate = row(1);
            when(store.unconfirmed()).thenReturn(List.of(candidate));
            when(decider.needsDraft(candidate, NO_LINES)).thenReturn(true);
            final AtomicReference<ReconcileRunner> runner = new AtomicReference<>();
            final AtomicReference<Thread> worker = new AtomicReference<>();
            when(reader.readShare(candidate)).thenAnswer(call -> {
                worker.set(Thread.currentThread());
                runner.get().stop();
                return NO_LINES;
            });
            runner.set(runner(reader, 1));

            assertThat(runner.get().run(lease)).as("the run's outcome").isEqualTo(RunOutcome.CUT_OFF);

            // The run does not wait for its read workers, so this one is waited for before its reads are judged.
            assertThat(worker.get().join(Duration.ofSeconds(5))).as("the read's worker has ended").isTrue();
            verify(decider).needsDraft(candidate, NO_LINES);
            verify(reader, never()).readDraft(any());
            verify(store, never()).resume(any(), any(), any());
            assertThat(finished(RunOutcome.CUT_OFF)).as("the row carried forward").isEqualTo(counts(1, 0, 0, 0));
        }

        @Test
        @DisplayName("A draft read returning after the cutoff is never acted on, and the run ends CUT_OFF")
        void a_draft_read_returning_after_the_cutoff_should_never_be_acted_on() {
            final UnconfirmedRow candidate = row(1);
            when(store.unconfirmed()).thenReturn(List.of(candidate));
            when(reader.readShare(candidate)).thenReturn(NO_LINES);
            when(decider.needsDraft(candidate, NO_LINES)).thenReturn(true);
            when(reader.readDraft(candidate)).thenAnswer(invocation -> {
                clock.set(lease.cutoffNanos());
                return new ReadOutcome.Failed("status=503");
            });

            assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.CUT_OFF);

            verify(decider, never()).decide(any(), any(), any());
            assertThat(finished(RunOutcome.CUT_OFF)).as("not counted as failed, only carried forward")
                    .isEqualTo(counts(1, 0, 0, 0));
        }
    }

    // ---------------------------------------------------------------- give-ups and their checks (FR-019, FR-021a)

    /**
     * Pass 3's give-up, and passes 2 and 4: the reserved checks sized from what the queue needs, the expiry of the
     * give-ups past their verification period before any read, and the further checks with time left (FR-019,
     * FR-021a; US3 scenario 11; plan.md, One run and Reserved checks).
     */
    @Nested
    @DisplayName("ReservedChecks (FR-019, FR-021a)")
    class ReservedChecks {

        /** The limit pass 2 asks the store for, when the queue needs the given number of checks. */
        private int reservedFor(final int needed) {
            clearInvocations(store);
            when(store.checksNeeded(any())).thenReturn(needed);
            runner(reader, 3).run(lease);
            final ArgumentCaptor<Integer> limit = ArgumentCaptor.forClass(Integer.class);
            verify(store, times(2)).giveUpChecks(eq(LOCKED_AT), limit.capture());
            return limit.getAllValues().getFirst();
        }

        private GiveUpCheckRow expiredCheck(final int number) {
            return new GiveUpCheckRow(BULK, null, UUID.fromString("e1000000-0000-4000-8000-%012d".formatted(number)), 5,
                    Step.SHARE_SENT, 1, Set.of(), null, null, LOCKED_AT, LOCKED_AT, SUBMITTER,
                    LocalDate.parse("2026-12-01"), 1, true);
        }

        @Test
        @DisplayName("Reserved = min(max, max(perRun, needed)), needed as the store works it out")
        void reserved_checks_should_be_what_the_queue_needs_between_the_least_and_the_most() {
            assertThat(reservedFor(0)).as("none needed: the least").isEqualTo(PER_RUN);
            assertThat(reservedFor(PER_RUN)).as("the least needed").isEqualTo(PER_RUN);
            assertThat(reservedFor(PER_RUN + 1)).as("one more than the least").isEqualTo(PER_RUN + 1);
            assertThat(reservedFor(MAX_PER_RUN)).as("the most needed").isEqualTo(MAX_PER_RUN);
            assertThat(reservedFor(MAX_PER_RUN + 1)).as("one more than the most").isEqualTo(MAX_PER_RUN);
            assertThat(reservedFor(Integer.MAX_VALUE)).as("the largest count").isEqualTo(MAX_PER_RUN);
        }

        @Test
        @DisplayName("What the queue needs is worked out after the run's expiries, for runs an interval and a lease apart")
        void checks_needed_should_be_worked_out_after_the_expiries() {
            when(store.expiredGiveUps()).thenReturn(List.of(expiredCheck(1)));
            when(store.expire(lease, expiredCheck(1), observer)).thenReturn(true);

            assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.COMPLETED);

            final InOrder order = inOrder(store);
            order.verify(store).expire(lease, expiredCheck(1), observer);
            order.verify(store).checksNeeded(Duration.ofMinutes(5).plus(MOST));
            order.verify(store).giveUpChecks(LOCKED_AT, PER_RUN);
        }

        @Test
        @DisplayName("An expiry that ends pass 2 leaves the live checks loaded with it carried forward, each once")
        void live_checks_should_be_carried_forward_when_an_expiry_among_them_stops_the_run() {
            when(store.giveUpChecks(LOCKED_AT, PER_RUN)).thenReturn(List.of(check(1), expiredCheck(1), check(2),
                    expiredCheck(2), check(3)));
            when(store.expire(lease, expiredCheck(1), observer)).thenReturn(true);
            when(store.expire(lease, expiredCheck(2), observer)).thenThrow(new RunFailedException("23514"));

            assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.FAILED);

            verify(reader, never()).readShare(any());
            assertThat(finished(RunOutcome.FAILED)).as("one expired; the failed expiry and three live checks carried")
                    .isEqualTo(new RunCounts(Map.of(), 0, 0, 0, 0, 0, 0, 0, 1, 4, 0, 0, 0));
        }

        @Test
        @DisplayName("Each check is read in the store's order (least recently checked first), decided and written")
        void reserved_checks_should_be_read_decided_and_written_in_the_stores_order() {
            final List<GiveUpCheckRow> checks = List.of(check(1), check(2), check(3));
            when(store.giveUpChecks(LOCKED_AT, PER_RUN)).thenReturn(checks);
            when(reader.readShare(any())).thenReturn(NO_LINES);
            final RowDecision.CheckOutcome corrected = new RowDecision.CheckOutcome(GiveUpCheck.CORRECTED, SUBMITTER,
                    LOCKED_AT);
            final RowDecision.CheckOutcome verified = new RowDecision.CheckOutcome(GiveUpCheck.VERIFIED, null, null);
            when(decider.check(checks.get(0), NO_LINES)).thenReturn(corrected);
            when(decider.check(checks.get(1), NO_LINES)).thenReturn(verified);
            when(store.correct(lease, checks.get(0), corrected, observer)).thenReturn(true);
            when(store.recordCheck(any(), any(), any(), any())).thenReturn(true);

            assertThat(runner(reader, 2).run(lease)).isEqualTo(RunOutcome.COMPLETED);

            final InOrder order = inOrder(store);
            order.verify(store).correct(lease, checks.get(0), corrected, observer);
            order.verify(store).recordCheck(lease, checks.get(1), verified, observer);
            order.verify(store).recordCheck(lease, checks.get(2), CHECKED_ONLY, observer);
            assertThat(finished(RunOutcome.COMPLETED)).as("three checks made: one verified, one corrected")
                    .isEqualTo(new RunCounts(Map.of(), 0, 0, 0, 0, 3, 1, 1, 0, 0, 0, 0, 0));
        }

        @Test
        @DisplayName("Pass 2 first expires the give-ups past their verification period, with no read, before any read")
        void give_ups_past_their_period_should_be_expired_before_any_read() {
            final GiveUpCheckRow expired = expiredCheck(1);
            final GiveUpCheckRow expiredSince = expiredCheck(2);
            final UnconfirmedRow only = row(1);
            when(store.expiredGiveUps()).thenReturn(List.of(expired));
            when(store.giveUpChecks(LOCKED_AT, PER_RUN)).thenReturn(List.of(expiredSince, check(1)));
            when(store.unconfirmed()).thenReturn(List.of(only));
            when(store.expire(any(), any(), any())).thenReturn(true);
            when(store.recordCheck(any(), any(), any(), any())).thenReturn(true);
            when(reader.readShare(any())).thenReturn(NO_LINES);

            assertThat(runner(reader, 2).run(lease)).isEqualTo(RunOutcome.COMPLETED);

            final InOrder order = inOrder(store, reader);
            order.verify(store).expire(lease, expired, observer);
            order.verify(reader).readShare(check(1));
            order.verify(reader).readShare(only);
            verify(store).expire(lease, expiredSince, observer);
            verify(reader, never()).readShare(expired);
            verify(reader, never()).readShare(expiredSince);
            verify(decider, never()).check(eq(expired), any());
            assertThat(finished(RunOutcome.COMPLETED)).as("two expired, one check made")
                    .isEqualTo(new RunCounts(Map.of(), 0, 0, 0, 0, 1, 0, 0, 2, 0, 0, 0, 0));
        }

        @Test
        @DisplayName("Pass 4 checks more with time left; a row checked in pass 2 or given up in pass 3 is not read again")
        void further_checks_should_read_only_rows_not_met_in_the_run() {
            final UnconfirmedRow overdue = row(1);
            final GiveUpCheckRow givenUpNow = new GiveUpCheckRow(BULK, null, overdue.hearingId(), 4, Step.SHARE_SENT, 1,
                    Set.of(), null, null, LOCKED_AT, LOCKED_AT, SUBMITTER, LocalDate.parse("2026-12-01"), 1, false);
            final RowDecision.GiveUp giveUp = new RowDecision.GiveUp(ReconcileStatus.NOT_SHARED,
                    ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.UNVERIFIED);
            when(store.giveUpChecks(LOCKED_AT, PER_RUN)).thenReturn(List.of(check(1)));
            when(store.unconfirmed()).thenReturn(List.of(overdue));
            when(store.giveUpChecks(LOCKED_AT, MAX_PER_RUN)).thenReturn(List.of(check(1), givenUpNow, check(2),
                    check(3)));
            when(reader.readShare(any())).thenReturn(NO_LINES);
            when(decider.decide(overdue, NO_LINES)).thenReturn(giveUp);
            when(store.giveUp(lease, overdue, giveUp, observer)).thenReturn(true);
            when(store.recordCheck(any(), any(), any(), any())).thenReturn(true);

            assertThat(runner(reader, 2).run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(reader, times(1)).readShare(check(1));
            verify(reader, never()).readShare(givenUpNow);
            verify(reader).readShare(check(2));
            verify(reader).readShare(check(3));
            assertThat(finished(RunOutcome.COMPLETED)).as("one given up unverified, three checks made")
                    .isEqualTo(new RunCounts(Map.of(), 0, 0, 0, 1, 3, 0, 0, 0, 0, 0, 0, 0));
        }

        @Test
        @DisplayName("Pass 4 makes no check without time for a read: its rows are carried forward")
        void further_checks_should_wait_for_time_left() {
            final List<UnconfirmedRow> rows = rows(1);
            when(store.unconfirmed()).thenReturn(rows);
            when(reader.readShare(rows.getFirst())).thenAnswer(call -> {
                clock.set(lease.cutoffNanos() - Duration.ofSeconds(11).toNanos());
                return NO_LINES;
            });

            assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(store, never()).giveUpChecks(LOCKED_AT, MAX_PER_RUN);
            verify(decider, never()).check(any(), any());
        }

        @Test
        @DisplayName("Pass 3 writes each give-up and counts it verified or not; an UNATTRIBUTED one counts unverified")
        void give_ups_should_be_written_and_counted() {
            final List<UnconfirmedRow> rows = rows(4);
            when(store.unconfirmed()).thenReturn(rows);
            when(reader.readShare(any())).thenReturn(NO_LINES);
            final List<RowDecision.GiveUp> giveUps = List.of(
                    new RowDecision.GiveUp(ReconcileStatus.NOT_SHARED, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED,
                            GiveUpCheck.VERIFIED),
                    new RowDecision.GiveUp(ReconcileStatus.NOT_SHARED, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED,
                            GiveUpCheck.UNVERIFIED),
                    new RowDecision.GiveUp(ReconcileStatus.SHARED_ELSEWHERE, ReconcileFailureCode.UNATTRIBUTED, null),
                    new RowDecision.GiveUp(ReconcileStatus.NOT_SHARED, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED,
                            GiveUpCheck.VERIFIED));
            for (int index = 0; index < rows.size(); index++) {
                when(decider.decide(rows.get(index), NO_LINES)).thenReturn(giveUps.get(index));
                when(store.giveUp(lease, rows.get(index), giveUps.get(index), observer)).thenReturn(index < 3);
            }

            assertThat(runner(reader, 2).run(lease)).isEqualTo(RunOutcome.COMPLETED);

            final InOrder order = inOrder(store);
            for (int index = 0; index < rows.size(); index++) {
                order.verify(store).giveUp(lease, rows.get(index), giveUps.get(index), observer);
            }
            verify(store, never()).settle(any(), any(), any());
            assertThat(finished(RunOutcome.COMPLETED)).as("one verified, two unverified, the lost one carried forward")
                    .isEqualTo(new RunCounts(Map.of(), 0, 0, 1, 2, 0, 0, 0, 0, 1, 0, 0, 0));
        }

        @Test
        @DisplayName("A check whose write is lost to a late success is carried forward; a failed read is counted")
        void a_lost_check_write_should_be_carried_forward() {
            when(store.giveUpChecks(LOCKED_AT, PER_RUN)).thenReturn(List.of(check(1), check(2)));
            when(reader.readShare(check(1))).thenReturn(new ReadOutcome.Failed("status=503"));
            when(reader.readShare(check(2))).thenReturn(NO_LINES);
            final RowDecision.CheckOutcome verified = new RowDecision.CheckOutcome(GiveUpCheck.VERIFIED, null, null);
            when(decider.check(check(2), NO_LINES)).thenReturn(verified);
            when(store.recordCheck(lease, check(1), CHECKED_ONLY, observer)).thenReturn(true);
            when(store.recordCheck(lease, check(2), verified, observer)).thenReturn(false);

            assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(decider).check(check(1), new ReadOutcome.Failed("status=503"));
            assertThat(finished(RunOutcome.COMPLETED)).as("two checks made, the lost one carried forward")
                    .isEqualTo(new RunCounts(Map.of(), 0, 0, 0, 0, 2, 0, 0, 0, 1, 0, 1, 0));
        }

        @Test
        @DisplayName("An expiry whose write is lost to a late success is carried forward, not counted expired")
        void a_lost_expiry_should_be_carried_forward() {
            when(store.expiredGiveUps()).thenReturn(List.of(expiredCheck(1), expiredCheck(2)));
            when(store.expire(lease, expiredCheck(1), observer)).thenReturn(true);
            when(store.expire(lease, expiredCheck(2), observer)).thenReturn(false);

            assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(reader, never()).readShare(any());
            assertThat(finished(RunOutcome.COMPLETED)).as("one expired, the lost one carried forward")
                    .isEqualTo(new RunCounts(Map.of(), 0, 0, 0, 0, 0, 0, 0, 1, 1, 0, 0, 0));
        }

        @Test
        @DisplayName("A check decided as anything but a check outcome: FAILED once, thrown on, nothing written")
        void a_check_decided_as_no_check_outcome_should_fail_the_run() {
            when(store.giveUpChecks(LOCKED_AT, PER_RUN)).thenReturn(List.of(check(1)));
            when(reader.readShare(check(1))).thenReturn(NO_LINES);
            when(decider.check(check(1), NO_LINES)).thenReturn(new RowDecision.Unchanged());

            assertThatThrownBy(() -> runner(reader, 1).run(lease)).isInstanceOf(IllegalStateException.class)
                    .hasMessage("A give-up check decided no check outcome");

            verify(store, never()).recordCheck(any(), any(), any(), any());
            verify(store, never()).correct(any(), any(), any(), any());
            verify(store, never()).unconfirmed();
            assertThat(finished(RunOutcome.FAILED)).as("the check made, its row carried forward")
                    .isEqualTo(new RunCounts(Map.of(), 0, 0, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0));
        }

        @Test
        @DisplayName("A give-up, check or expiry cut off stops the run as CUT_OFF; one failed, as FAILED")
        void a_give_up_check_or_expiry_cut_off_or_failed_should_stop_the_run() {
            when(store.expiredGiveUps()).thenReturn(List.of(expiredCheck(1), expiredCheck(2)));
            when(store.expire(lease, expiredCheck(1), observer)).thenThrow(new RunCutOffException("LEASE_LOST"));

            assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.CUT_OFF);

            verify(store, never()).expire(lease, expiredCheck(2), observer);
            verify(store, never()).unconfirmed();
            assertThat(finished(RunOutcome.CUT_OFF)).as("both expiries carried forward").isEqualTo(counts(2, 0, 0, 0));

            clearInvocations(store, observer);
            when(store.expiredGiveUps()).thenReturn(List.of());
            when(store.giveUpChecks(LOCKED_AT, PER_RUN)).thenReturn(List.of(check(1)));
            when(reader.readShare(any())).thenReturn(NO_LINES);
            when(store.recordCheck(lease, check(1), CHECKED_ONLY, observer)).thenThrow(new RunFailedException("23514"));

            assertThat(runner(reader, 1).run(lease)).isEqualTo(RunOutcome.FAILED);

            verify(store, never()).unconfirmed();
            assertThat(finished(RunOutcome.FAILED)).as("the check made, its row carried forward")
                    .isEqualTo(new RunCounts(Map.of(), 0, 0, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0));
        }
    }
}

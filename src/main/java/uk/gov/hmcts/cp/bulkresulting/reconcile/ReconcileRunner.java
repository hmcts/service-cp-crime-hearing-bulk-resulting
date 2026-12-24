package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.LongSupplier;

/**
 * One reconcile run under its lease (006 plan.md, One run and Run, lock and fence; FR-007, FR-011,
 * FR-027). The passes, in order:
 *
 * <ol>
 *   <li>free the orphaned slots: each taken slot no PENDING or IN_PROGRESS row records;</li>
 *   <li>expire the unverified give-ups past their verification period (not built yet, see below), then
 *       the reserved give-up checks, least recently checked first;</li>
 *   <li>every UNCONFIRMED row in the store's order (give-up deadline first): its share read, then its
 *       decision and change;</li>
 *   <li>with time left, further give-up checks.</li>
 * </ol>
 *
 * <p>Reads run on a bounded executor of {@code readsInFlight} threads, at most that many at once; the
 * decisions and the changes are made on the run's thread in the store's order, with no read open
 * during a change of the run's own. A read starts only while its connect and read timeouts fit before
 * the cutoff on the monotonic clock ({@link RunLease#cutoffNanos()}); a read that returns after the
 * cutoff is never acted on. Each row is read at most once in a run. Work not reached is left
 * unchanged and counted as carried forward, however the run stops. A change cut off by its fence stops
 * the run as {@link RunOutcome#CUT_OFF}, a failed one as {@link RunOutcome#FAILED}; any other failure,
 * a read's included, also ends the run as failed and is thrown on. {@link ReconcileObserver#runFinished} is called exactly once.</p>
 *
 * <p>Built so far (006 tasks.md, T019): the passes, admission and outcome. Not built yet: pass 2's
 * first half, expiring the unverified give-ups past their verification period before any read (plan.md,
 * One run step 2), lands with US3 (T035, T036 here; T038 in the store); until then no
 * {@link GiveUpCheckRow#periodEnded()} is read and no give-up is expired. The give-up checks of passes 2
 * and 4 are read from the store and carried forward until their reads land (T036); a decision other than
 * {@link RowDecision.Unchanged} is carried forward until its story's change lands.</p>
 */
public class ReconcileRunner {

    private final ReconcileStore store;
    private final HearingRecordReader reader;
    private final ReconcileDecider decider;
    private final ReconcileObserver observer;
    private final ReconcileSettings settings;
    private final LongSupplier nanoTime;

    /**
     * Creates the runner.
     *
     * @param store    the store
     * @param reader   hearing's record
     * @param decider  the decisions
     * @param observer the observation hook
     * @param settings the settings
     * @param nanoTime the monotonic clock
     */
    public ReconcileRunner(final ReconcileStore store, final HearingRecordReader reader, final ReconcileDecider decider,
                           final ReconcileObserver observer, final ReconcileSettings settings,
                           final LongSupplier nanoTime) {
        this.store = store;
        this.reader = reader;
        this.decider = decider;
        this.observer = observer;
        this.settings = settings;
        this.nanoTime = nanoTime;
    }

    /**
     * Runs once under the lease.
     *
     * @param lease the run's lease
     * @return how the run ended
     */
    // The read executor is shut down, not awaited, in finally: a read still open at a stop is never acted on.
    @SuppressWarnings("PMD.CloseResource")
    public RunOutcome run(final RunLease lease) {
        final Tally tally = new Tally();
        final ExecutorService reads = Executors.newFixedThreadPool(settings.readsInFlight());
        RunOutcome outcome = RunOutcome.FAILED;
        try {
            final Set<Key> seen = new HashSet<>();
            freeOrphans(lease, tally);
            reservedChecks(lease.lockedAt(), tally, seen);
            unconfirmed(lease, tally, reads);
            furtherChecks(lease, tally, seen);
            outcome = RunOutcome.COMPLETED;
        } catch (final RunCutOffException cutOff) {
            outcome = RunOutcome.CUT_OFF;
        } catch (final RunFailedException failed) {
            outcome = RunOutcome.FAILED;
        } finally {
            reads.shutdownNow();
            // Start is the lease's time on the database clock; end adds the run's monotonic elapsed time.
            final Instant end = lease.lockedAt().plusNanos(nanoTime.getAsLong() - lease.acquiredNanos());
            observer.runFinished(lease.runId(), outcome, lease.lockedAt(), end, tally.counts());
        }
        return outcome;
    }

    /** Pass 1. */
    private void freeOrphans(final RunLease lease, final Tally tally) {
        final List<TakenSlot> orphans = store.takenSlots().stream().filter(slot -> !slot.recorded()).toList();
        int index = 0;
        try {
            while (index < orphans.size()) {
                if (store.freeOrphan(lease, orphans.get(index))) {
                    tally.slotsFreed++;
                }
                index++;
            }
        } finally {
            // Whatever stopped the pass, the slots not reached are carried forward.
            tally.carriedForward += orphans.size() - index;
        }
    }

    /** Pass 2: the reserved checks, carried forward until their reads land. */
    private void reservedChecks(final Instant runStart, final Tally tally, final Set<Key> seen) {
        final List<GiveUpCheckRow> checks = store.giveUpChecks(runStart, settings.giveUpChecksPerRun());
        checks.forEach(check -> seen.add(new Key(check.bulkId(), check.hearingId())));
        tally.carriedForward += checks.size();
    }

    /** Pass 3. */
    private void unconfirmed(final RunLease lease, final Tally tally, final ExecutorService reads) {
        final List<UnconfirmedRow> rows = store.unconfirmed(lease.lockedAt());
        final Deque<Pending> window = new ArrayDeque<>();
        int next = 0;
        try {
            while (next < rows.size() || !window.isEmpty()) {
                if (next < rows.size() && window.size() < settings.readsInFlight() && timeForRead(lease)) {
                    window.add(read(reads, rows.get(next)));
                    next++;
                } else if (window.isEmpty()) {
                    tally.carriedForward += rows.size() - next;
                    next = rows.size();
                } else {
                    final Pending head = window.peek();
                    act(lease, tally, head.row(), await(head.outcome()));
                    window.poll();
                }
            }
        } finally {
            // Whatever stopped the pass, the open reads and the rows not read are carried forward.
            tally.carriedForward += window.size() + rows.size() - next;
        }
    }

    private Pending read(final ExecutorService reads, final UnconfirmedRow row) {
        return new Pending(row, reads.submit(() -> reader.readShare(row)));
    }

    private void act(final RunLease lease, final Tally tally, final UnconfirmedRow row, final ReadOutcome outcome) {
        if (outcome instanceof ReadOutcome.Failed) {
            tally.readsFailed++;
        } else if (outcome instanceof ReadOutcome.Refused) {
            tally.readsRefused++;
        }
        if (nanoTime.getAsLong() - lease.cutoffNanos() >= 0) {
            tally.carriedForward++;
        } else if (!(decider.decide(row, outcome) instanceof RowDecision.Unchanged)) {
            tally.carriedForward++;
        }
    }

    /** Pass 4: with time left, further checks not already met in this run, carried forward until their reads land. */
    private void furtherChecks(final RunLease lease, final Tally tally, final Set<Key> seen) {
        if (timeForRead(lease)) {
            for (final GiveUpCheckRow check : store.giveUpChecks(lease.lockedAt(), settings.giveUpChecksMaxPerRun())) {
                if (seen.add(new Key(check.bulkId(), check.hearingId()))) {
                    tally.carriedForward++;
                }
            }
        }
    }

    /** A read starts only while its connect and read timeouts fit before the cutoff. */
    private boolean timeForRead(final RunLease lease) {
        return lease.cutoffNanos() - nanoTime.getAsLong()
                >= settings.connectTimeout().plus(settings.readTimeout()).toNanos();
    }

    private static ReadOutcome await(final Future<ReadOutcome> outcome) {
        try {
            return outcome.get();
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The reconcile run was interrupted", interrupted);
        } catch (final ExecutionException failed) {
            throw failed.getCause() instanceof RuntimeException runtime ? runtime
                    : new IllegalStateException("A reconcile read failed", failed.getCause());
        }
    }

    /** A read under way. */
    private record Pending(UnconfirmedRow row, Future<ReadOutcome> outcome) {
    }

    /** A row's identity within a run. */
    private record Key(UUID bulkId, UUID hearingId) {
    }

    /** The run's counts as they grow, on the run's thread only. */
    private static final class Tally {

        private int carriedForward;
        private int slotsFreed;
        private int readsFailed;
        private int readsRefused;

        private RunCounts counts() {
            return new RunCounts(Map.of(), 0, 0, 0, 0, 0, 0, 0, 0, carriedForward, slotsFreed, readsFailed,
                    readsRefused);
        }
    }
}

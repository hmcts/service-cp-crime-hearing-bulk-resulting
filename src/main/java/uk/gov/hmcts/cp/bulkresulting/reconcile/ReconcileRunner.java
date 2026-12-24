package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
 * <p>Reads run on a bounded executor of {@code readsInFlight} threads ({@code reconcile-read-<n>}), at
 * most that many at once; the decisions and the changes are made on the run's thread in the store's
 * order, with no read open during a change of the run's own. No remote call runs inside a fenced change:
 * a change holds only database statements. A read starts only while its connect and read timeouts fit before
 * the cutoff on the monotonic clock ({@link RunLease#cutoffNanos()}), checked when it is admitted and
 * again on its worker just before the call; a read whose worker finds no time left is not made and its
 * row is carried forward. The run waits on a read only for the time left to the cutoff: once the
 * cutoff passes, with a read still open or one returned after it, the run stops as
 * {@link RunOutcome#CUT_OFF}, nothing returned after the cutoff is acted on, and the open reads are
 * abandoned and carried forward. Each row is read at most once in a run. Work not reached is left
 * unchanged and counted as carried forward, however the run stops. A change cut off by its fence stops
 * the run as {@link RunOutcome#CUT_OFF}, a failed one as {@link RunOutcome#FAILED}; any other failure,
 * a read's included, also ends the run as failed and is thrown on. Asked to {@link #stop()} as the service
 * closes, the run stops between rows as {@link RunOutcome#CUT_OFF}: no new read or change starts, and a
 * read already returned is not acted on. A row whose batch template is not a JSON array (no line count)
 * is read but never decided: it is left unchanged, counted as carried forward, and named in one ERROR
 * line a run by its batch reference and the column, as 003 FR-028 names a corrupted batch.
 * {@link ReconcileObserver#runFinished} is called exactly once.</p>
 *
 * <p>Built so far (006 tasks.md, T019): the passes, admission and outcome. Not built yet: pass 2's
 * first half, expiring the unverified give-ups past their verification period before any read (plan.md,
 * One run step 2), lands with US3 (T035, T036 here; T038 in the store); until then no
 * {@link GiveUpCheckRow#periodEnded()} is read and no give-up is expired. The give-up checks of passes 2
 * and 4 are read from the store and carried forward until their reads land (T036). Pass 3 writes each
 * settling decision ({@link RowDecision.Settle}, {@link RowDecision.Conflict}, {@link RowDecision.NotEligible};
 * T032) through {@link ReconcileStore#settle}, counted by the status written, or carried forward when its
 * compare-and-set is lost to another writer; any other decision but {@link RowDecision.Unchanged} is carried
 * forward until its story's change lands.</p>
 */
public class ReconcileRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReconcileRunner.class);
    private static final String NO_TIME_LEFT = "NO_TIME_LEFT";
    private static final String STOPPED = "STOPPED";
    private static final ThreadFactory READ_THREADS = Thread.ofPlatform().name("reconcile-read-", 0).factory();

    private final ReconcileStore store;
    private final HearingRecordReader reader;
    private final ReconcileDecider decider;
    private final ReconcileObserver observer;
    private final ReconcileSettings settings;
    private final LongSupplier nanoTime;
    private volatile boolean stopping;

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
     * Asks a run under way to stop between rows, as the service closes: no new read or change starts after
     * it, the run ends as {@link RunOutcome#CUT_OFF} and its work not reached is carried forward. A runner
     * stopped stays stopped.
     */
    public void stop() {
        stopping = true;
    }

    /** Ends the run between rows once {@link #stop()} has been asked. */
    private void stopIfAsked() {
        if (stopping) {
            throw new RunCutOffException(STOPPED);
        }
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
        final ExecutorService reads = Executors.newFixedThreadPool(settings.readsInFlight(), READ_THREADS);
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
                stopIfAsked();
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
        final List<UnconfirmedRow> rows = store.unconfirmed();
        final Deque<Pending> window = new ArrayDeque<>();
        int next = 0;
        try {
            while (next < rows.size() || !window.isEmpty()) {
                stopIfAsked();
                if (next < rows.size() && window.size() < settings.readsInFlight() && timeForRead(lease)) {
                    window.add(read(reads, lease, rows.get(next)));
                    next++;
                } else if (window.isEmpty()) {
                    tally.carriedForward += rows.size() - next;
                    next = rows.size();
                } else {
                    final Pending head = window.peek();
                    final Optional<ReadOutcome> outcome = await(lease, head.outcome());
                    stopIfAsked();
                    if (outcome.isPresent()) {
                        act(lease, tally, head.row(), outcome.get());
                    } else {
                        tally.carriedForward++;
                    }
                    window.poll();
                }
            }
        } finally {
            // Whatever stopped the pass, the open reads and the rows not read are carried forward.
            tally.carriedForward += window.size() + rows.size() - next;
        }
    }

    /** Submits the row's read; its worker checks admission again just before the call and, with no time left, makes none. */
    private Pending read(final ExecutorService reads, final RunLease lease, final UnconfirmedRow row) {
        return new Pending(row, reads.submit(
                () -> timeForRead(lease) ? Optional.of(reader.readShare(row)) : Optional.<ReadOutcome>empty()));
    }

    private void act(final RunLease lease, final Tally tally, final UnconfirmedRow row, final ReadOutcome outcome) {
        if (outcome instanceof ReadOutcome.Failed) {
            tally.readsFailed++;
        } else if (outcome instanceof ReadOutcome.Refused) {
            tally.readsRefused++;
        }
        if (nanoTime.getAsLong() - lease.cutoffNanos() >= 0) {
            throw new RunCutOffException(NO_TIME_LEFT);
        }
        if (row.templateLineCount() == null) {
            // Left unchanged, undecided and counted, and named once a run so the row stuck on it is seen.
            LOGGER.error("Reconcile row left unchanged: the stored batch template is not a JSON array: batch={}, "
                    + "column=bulk_resulting.template", row.bulkRef().logRef());
            tally.carriedForward++;
        } else {
            final RowDecision decision = decider.decide(row, outcome);
            final String settled = settledStatus(decision);
            if (settled != null) {
                settle(lease, tally, row, decision, settled);
            } else if (!(decision instanceof RowDecision.Unchanged)) {
                tally.carriedForward++;
            }
        }
    }

    /** Writes a settling decision: counted by the status written, or carried forward when another writer won. */
    private void settle(final RunLease lease, final Tally tally, final UnconfirmedRow row, final RowDecision decision,
                        final String status) {
        if (store.settle(lease, row, decision)) {
            tally.settled.merge(status, 1, Integer::sum);
        } else {
            tally.carriedForward++;
        }
    }

    /** The status a settling decision writes, or null for a decision that settles nothing. */
    private static String settledStatus(final RowDecision decision) {
        final String status;
        if (decision instanceof RowDecision.Settle settle) {
            status = settle.status().name();
        } else if (decision instanceof RowDecision.Conflict) {
            status = "CONFLICT";
        } else if (decision instanceof RowDecision.NotEligible) {
            status = "NOT_ELIGIBLE";
        } else {
            status = null;
        }
        return status;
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

    /**
     * Waits for a read no longer than the time left to the cutoff: empty when its worker made no read;
     * the run cut off when the cutoff passes first.
     */
    private Optional<ReadOutcome> await(final RunLease lease, final Future<Optional<ReadOutcome>> outcome) {
        final long left = lease.cutoffNanos() - nanoTime.getAsLong();
        if (left <= 0) {
            throw new RunCutOffException(NO_TIME_LEFT);
        }
        try {
            return outcome.get(left, TimeUnit.NANOSECONDS);
        } catch (final TimeoutException timedOut) {
            throw new RunCutOffException(NO_TIME_LEFT, timedOut);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The reconcile run was interrupted", interrupted);
        } catch (final ExecutionException failed) {
            throw failed.getCause() instanceof RuntimeException runtime ? runtime
                    : new IllegalStateException("A reconcile read failed", failed.getCause());
        }
    }

    /** A read under way: empty once done when its worker found no time left and made no read. */
    private record Pending(UnconfirmedRow row, Future<Optional<ReadOutcome>> outcome) {
    }

    /** A row's identity within a run. */
    private record Key(UUID bulkId, UUID hearingId) {
    }

    /** The run's counts as they grow, on the run's thread only. */
    private static final class Tally {

        private final Map<String, Integer> settled = new HashMap<>();
        private int carriedForward;
        private int slotsFreed;
        private int readsFailed;
        private int readsRefused;

        private RunCounts counts() {
            return new RunCounts(settled, 0, 0, 0, 0, 0, 0, 0, 0, carriedForward, slotsFreed, readsFailed,
                    readsRefused);
        }
    }
}

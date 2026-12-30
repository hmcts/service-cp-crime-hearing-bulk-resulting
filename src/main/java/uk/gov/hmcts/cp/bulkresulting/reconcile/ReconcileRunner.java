package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * One reconcile run under its lease (006 plan.md, One run and Run, lock and fence; FR-007, FR-011,
 * FR-027). The passes, in order:
 *
 * <ol>
 *   <li>free the orphaned slots: each taken slot no PENDING or IN_PROGRESS row records;</li>
 *   <li>expire the unverified give-ups past their verification period, with no read, then check the
 *       reserved number of unverified give-ups, least recently checked first;</li>
 *   <li>every UNCONFIRMED row in the store's order (give-up deadline first): its share read, then its
 *       decision and change;</li>
 *   <li>with time left, further give-up checks.</li>
 * </ol>
 *
 * <p>The reserved number is sized from what the queue of unverified give-ups needs (plan.md, Reserved checks;
 * FR-021a): after the expiries, the store works out the checks a run must make for each give-up not read yet
 * to be reached in the runs left before its period ends ({@link ReconcileStore#checksNeeded}), and the run
 * reserves min(giveUpChecksMaxPerRun, max(giveUpChecksPerRun, needed)) checks. So, up to the supported backlog,
 * each give-up is read within its period whether the checks verify or fail, however large the UNCONFIRMED
 * backlog.</p>
 *
 * <p>Reads run on a bounded executor of {@code readsInFlight} threads ({@code reconcile-read-<n>}), at
 * most that many at once; the decisions and the changes are made on the run's thread in the store's
 * order. Reads of later rows may still be open on the read pool while the run's thread makes a row's
 * change, but no remote call runs inside a fenced change: a change holds only database statements. A read starts only while its connect and read timeouts fit before
 * the cutoff on the monotonic clock ({@link RunLease#cutoffNanos()}), checked when it is admitted and
 * again on its worker just before the call; a read whose worker finds no time left is not made, and the
 * run ends as {@link RunOutcome#CUT_OFF} with its row carried forward. The run waits on a read only for the time left to the cutoff: once the
 * cutoff passes, with a read still open or one returned after it, the run stops as
 * {@link RunOutcome#CUT_OFF}, nothing returned after the cutoff is acted on, and the open reads are
 * abandoned and carried forward. Each row is read at most once in a run. Work not reached is left
 * unchanged and counted as carried forward, however the run stops. A change cut off by its fence stops
 * the run as {@link RunOutcome#CUT_OFF}, a failed one as {@link RunOutcome#FAILED}; any other failure,
 * a read's included, also ends the run as failed and is thrown on. A store query that returns at or after
 * the cutoff, or a read whose worker finds no time left for it, ends the run as {@link RunOutcome#CUT_OFF},
 * the work loaded carried forward; a run whose own admission finds too little time for one more read
 * before the cutoff carries the rest forward and completes. Asked to {@link #stop()} as the service
 * closes, the run stops as {@link RunOutcome#CUT_OFF}: no new pass, read or change starts (each pass, each
 * row and each read's worker looks for the stop first), a wait on a read still unanswered wakes within one
 * wait slice, and a read already returned is not acted on. A run interrupted while it waits on a read (the
 * task scheduler's {@code shutdownNow()} as it closes, the only interrupter) ends the same way, CUT_OFF,
 * with the interrupt kept. A row whose batch template is not a JSON array (no line count)
 * is read but never decided: it is left unchanged, counted as carried forward, and named in one ERROR
 * line a run by its batch reference and the column, as 003 FR-028 names a corrupted batch. A read is
 * counted as failed or refused before its decision; a refused read of a row parked
 * ALL_TARGETS_SHARED_PENDING is counted as failed, as FR-012 makes it a failed read for that park.
 * {@link ReconcileObserver#runFinished} is called exactly once, after the run's one {@code job run finished} line
 * (INFO, WARN when failed) with the job ({@code reconcile}), the run's id, how it ended, its start and end and every
 * count in the MDC for that line only; it is called in its own {@code finally}, so a line that fails to write does
 * not keep it from being called, and a failure already leaving the run stays the one thrown, the line's added to it
 * as suppressed.</p>
 *
 * <p>The passes, admission and outcome (006 tasks.md, T019, T032 and T036). Pass 2 and pass 4
 * read each check, decide it ({@link ReconcileDecider#check}) and write it through
 * {@link ReconcileStore#correct} (CORRECTED) or {@link ReconcileStore#recordCheck}; a give-up past its
 * verification period is expired through {@link ReconcileStore#expire}, never read. Pass 3 writes each
 * settling decision ({@link RowDecision.Settle}, {@link RowDecision.Conflict}, {@link RowDecision.NotEligible})
 * through {@link ReconcileStore#settle}, counted by the status written, and each {@link RowDecision.GiveUp}
 * through {@link ReconcileStore#giveUp}, counted verified or not (an UNATTRIBUTED give-up has no verifying
 * read); a write whose compare-and-set is lost to another writer is carried forward. A row read in a pass is
 * not read again in the run.</p>
 *
 * <p>Built with User Story 4 (006 tasks.md, T042): a resume or save-resend candidate whose day reads not shared
 * ({@link ReconcileDecider#needsDraft}) has its draft read next, once, on the same read worker, and is decided
 * from both reads; no other row has a draft read (FR-011). Each {@link RowDecision.Resume} is written through
 * {@link ReconcileStore#resume} and each {@link RowDecision.SaveResend} through {@link ReconcileStore#resendSave},
 * counted as resumed or as a save resent, or carried forward when another writer won. A draft read's failure or
 * refusal is counted as a share read's is.</p>
 *
 * <p>Built with User Stories 5 and 6 (006 tasks.md, T046 and T050): before the passes, each taken slot that no
 * row records is freed through {@link ReconcileStore#freeOrphan} and counted when the free took effect; a free lost
 * to another writer or skipped because its slot's lock is held, and the slots not reached, are carried forward; and every run ends with its one {@code job run finished} line, written
 * whatever its outcome.</p>
 */
public class ReconcileRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReconcileRunner.class);
    private static final String NO_TIME_LEFT = "NO_TIME_LEFT";
    /** The run line's field naming the job (007 telemetry.md). */
    private static final String JOB = "job";
    /** The run line's field holding the run's id. */
    private static final String RUN_ID = "runId";
    private static final String STOPPED = "STOPPED";
    /** The failed run line's field holding its cause, named as {@code RunFence}'s own failure line names it. */
    private static final String SQL_STATE = "sqlState";
    /** A SQLSTATE: five digits or upper-case letters (SQL standard, Class and Subclass). */
    private static final Pattern SQLSTATE = Pattern.compile("[0-9A-Z]{5}");
    /** The cause of a failure carrying a SQLSTATE not shaped as one, a fenced change's carrying none, or a failed classifier. */
    private static final String UNKNOWN_STATE = "unknown";
    /** The cause of a run that failed outside a fenced change on a failure carrying no SQLSTATE. */
    private static final String NO_STATE = "none";
    /** The longest single wait on a read before the run looks again for a stop and the time left. */
    private static final long WAIT_SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final ThreadFactory READ_THREADS = Thread.ofPlatform().name("reconcile-read-", 0).factory();

    private final ReconcileStore store;
    private final HearingRecordReader reader;
    private final ReconcileDecider decider;
    private final ReconcileObserver observer;
    private final ReconcileSettings settings;
    private final LongSupplier nanoTime;
    private final Function<Throwable, String> sqlStateOf;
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
        this(store, reader, decider, observer, settings, nanoTime, failure -> null);
    }

    /**
     * Creates the runner with the classifier that finds the SQLSTATE of a failure escaping the run outside a
     * fenced change (a store query failing), for the run line's {@code sqlState}.
     *
     * @param store      the store
     * @param reader     hearing's record
     * @param decider    the decisions
     * @param observer   the observation hook
     * @param settings   the settings
     * @param nanoTime   the monotonic clock
     * @param sqlStateOf the SQLSTATE a failure carries, or null when it carries none
     */
    public ReconcileRunner(final ReconcileStore store, final HearingRecordReader reader, final ReconcileDecider decider,
                           final ReconcileObserver observer, final ReconcileSettings settings,
                           final LongSupplier nanoTime, final Function<Throwable, String> sqlStateOf) {
        this.sqlStateOf = sqlStateOf;
        this.store = store;
        this.reader = reader;
        this.decider = decider;
        this.observer = observer;
        this.settings = settings;
        this.nanoTime = nanoTime;
    }

    /**
     * Asks a run under way to stop, as the service closes: no new pass, read or change starts after it, a
     * wait on a read still unanswered wakes within one wait slice (100 ms), the run ends as
     * {@link RunOutcome#CUT_OFF} and its work not reached is carried forward. A runner stopped stays
     * stopped.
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
    // The read executor is shut down, not awaited, in finally: a read still open at a stop is never acted on. Any
    // other failure, an Error included, is held only so that a failing run line is added to it, and thrown on.
    @SuppressWarnings({"PMD.CloseResource", "PMD.AvoidCatchingGenericException"})
    public RunOutcome run(final RunLease lease) {
        final Tally tally = new Tally();
        final ExecutorService reads = Executors.newFixedThreadPool(settings.readsInFlight(), READ_THREADS);
        RunOutcome outcome = RunOutcome.FAILED;
        Throwable escaping = null;
        String cause = null;
        try {
            final Set<Key> seen = new HashSet<>();
            freeOrphans(lease, tally);
            stopIfAsked();
            expire(lease, tally, store.expiredGiveUps(), seen);
            stopIfAsked();
            checks(lease, tally, reads, store.giveUpChecks(lease.lockedAt(), reserved()), seen);
            stopIfAsked();
            final List<UnconfirmedRow> rows = store.unconfirmed();
            rows.forEach(row -> seen.add(Key.from(row)));
            window(lease, tally, reads, rows, this::act);
            furtherChecks(lease, tally, reads, seen);
            outcome = RunOutcome.COMPLETED;
        } catch (final RunCutOffException cutOff) {
            outcome = RunOutcome.CUT_OFF;
        } catch (final RunFailedException failed) {
            outcome = RunOutcome.FAILED;
            cause = bounded(failed.sqlState());
        } catch (final Throwable other) {
            escaping = other;
            cause = escapingState(other);
            throw other;
        } finally {
            reads.shutdownNow();
            // Start is the lease's time on the database clock; end adds the run's monotonic elapsed time.
            final Instant end = lease.lockedAt().plusNanos(nanoTime.getAsLong() - lease.acquiredNanos());
            finish(lease, new Ended(outcome, cause), end, tally.counts(), escaping);
        }
        return outcome;
    }

    /**
     * Writes the run line, then calls {@link ReconcileObserver#runFinished} whatever the line did, so a line that
     * fails to write (a failing logging filter) never keeps the observer from hearing that the run ended. A failure
     * already leaving the run stays the one thrown, with the line's and the observer's failures, an Error included,
     * added to it as suppressed; with none, the first of those two is thrown on, the other added to it.
     */
    // The logging path and the observer may fail with anything; each failure is added to the one already leaving.
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private void finish(final RunLease lease, final Ended ended, final Instant end, final RunCounts counts,
                        final Throwable escaping) {
        Throwable failed = escaping;
        try {
            runLine(lease.runId(), ended, lease.lockedAt(), end, counts);
        } catch (final Throwable lineFailed) {
            failed = joined(failed, lineFailed);
        }
        try {
            observer.runFinished(lease.runId(), ended.outcome(), lease.lockedAt(), end, counts);
        } catch (final Throwable observerFailed) {
            failed = joined(failed, observerFailed);
        }
        if (escaping == null && failed != null) {
            throwUnchecked(failed);
        }
    }

    /**
     * The run line's {@code sqlState} for a failure escaping the run outside a fenced change: the SQLSTATE the
     * classifier finds, bounded, or {@code none} when it finds none. A classifier that fails gives {@code unknown},
     * its failure added to the run's own, so the run's own failure is still the one thrown.
     */
    // The classifier is configuration's and may fail with anything; its failure is kept on the run's, never lost.
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private String escapingState(final Throwable escaping) {
        String state;
        try {
            final String found = sqlStateOf.apply(escaping);
            state = found == null ? NO_STATE : bounded(found);
        } catch (final Throwable classifierFailed) {
            joined(escaping, classifierFailed);
            state = UNKNOWN_STATE;
        }
        return state;
    }

    /**
     * The failure already held, with the next added to it as suppressed; or the next when none is held. The very
     * same failure thrown again is held once, never suppressed into itself (which {@link Throwable#addSuppressed}
     * refuses); a different failure is added even when it is equal to the one held.
     */
    // Identity, not equals: addSuppressed refuses only the same object, and a failure may override equals.
    @SuppressWarnings("PMD.CompareObjectsWithEquals")
    private static Throwable joined(final Throwable held, final Throwable next) {
        final Throwable result;
        if (held == null) {
            result = next;
        } else {
            if (held != next) {
                held.addSuppressed(next);
            }
            result = held;
        }
        return result;
    }

    /** Throws an unchecked failure as it is; anything else (never expected here) wrapped, so it is never lost. */
    private static void throwUnchecked(final Throwable failure) {
        if (failure instanceof RuntimeException unchecked) {
            throw unchecked;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new IllegalStateException("Run finish failed", failure);
    }

    /** The SQLSTATE given when it is shaped as one, else {@code unknown}: never free text. */
    private static String bounded(final String sqlState) {
        return sqlState != null && SQLSTATE.matcher(sqlState).matches() ? sqlState : UNKNOWN_STATE;
    }

    /**
     * The run's one {@code job run finished} line (plan.md, Logging; FR-027): INFO, or WARN when the run failed,
     * with the job, the run's id, how it ended, its start and end and every count in the MDC for that line only, and,
     * on a failed run only, its cause as one bounded field, {@code sqlState}: the SQLSTATE {@code RunFence} classified
     * the failed change by, {@code unknown} when the failure carried none (or one not shaped as a SQLSTATE); or,
     * for a failure escaping the run outside a fenced change (a store query failing), the SQLSTATE it carries,
     * {@code none} when it carries none, or {@code unknown} when the classifier fails; never exception text. Once it
     * is written, what the MDC held under each name before is put back in {@code finally}, as the store's and the
     * reader's lines do. Counts and times only: no identifier of a batch, hearing or user.
     */
    private static void runLine(final UUID runId, final Ended ended, final Instant start, final Instant end,
                                final RunCounts counts) {
        final Map<String, String> fields = new LinkedHashMap<>();
        fields.put(JOB, "reconcile");
        fields.put(RUN_ID, runId.toString());
        fields.put("runResult", ended.outcome().name().toLowerCase(Locale.ROOT));
        if (ended.cause() != null) {
            fields.put(SQL_STATE, ended.cause());
        }
        fields.put("start", start.toString());
        fields.put("end", end.toString());
        fields.put("settled", counts.settledByStatus().toString());
        fields.put("resumed", Integer.toString(counts.resumed()));
        fields.put("savesResent", Integer.toString(counts.savesResent()));
        fields.put("givenUpVerified", Integer.toString(counts.givenUpVerified()));
        fields.put("givenUpUnverified", Integer.toString(counts.givenUpUnverified()));
        fields.put("checksMade", Integer.toString(counts.checksMade()));
        fields.put("verified", Integer.toString(counts.verified()));
        fields.put("corrected", Integer.toString(counts.corrected()));
        fields.put("expired", Integer.toString(counts.expired()));
        fields.put("carriedForward", Integer.toString(counts.carriedForward()));
        fields.put("slotsFreed", Integer.toString(counts.slotsFreed()));
        fields.put("readsFailed", Integer.toString(counts.readsFailed()));
        fields.put("readsRefused", Integer.toString(counts.readsRefused()));
        final Map<String, String> before = new HashMap<>();
        fields.keySet().forEach(name -> before.put(name, MDC.get(name)));
        try {
            fields.forEach(MDC::put);
            if (ended.outcome() == RunOutcome.FAILED) {
                LOGGER.warn("job run finished");
            } else {
                LOGGER.info("job run finished");
            }
        } finally {
            before.forEach(ReconcileRunner::restore);
        }
    }

    /** Puts back what the MDC held under the name given before a line's fields were put, or removes the name. */
    private static void restore(final String name, final String value) {
        if (value == null) {
            MDC.remove(name);
        } else {
            MDC.put(name, value);
        }
    }

    /** Pass 1. */
    private void freeOrphans(final RunLease lease, final Tally tally) {
        stopIfAsked();
        final List<TakenSlot> orphans = store.takenSlots().stream().filter(slot -> !slot.recorded()).toList();
        int index = 0;
        try {
            cutOffIfPassed(lease);
            while (index < orphans.size()) {
                stopIfAsked();
                if (store.freeOrphan(lease, orphans.get(index))) {
                    tally.slotsFreed++;
                } else {
                    // Lost to another writer, or its lock held: left for the next run, as a lost write in every pass.
                    tally.carriedForward++;
                }
                index++;
            }
        } finally {
            // Whatever stopped the pass, the slots not reached are carried forward.
            tally.carriedForward += orphans.size() - index;
        }
    }

    /**
     * The reserved checks for a run: min(max, max(perRun, needed)), needed being what the queue of unverified
     * give-ups asks of this run, for runs at most an interval and a lease apart.
     */
    private int reserved() {
        final int needed = store.checksNeeded(settings.interval().plus(settings.lockAtMostFor()));
        return Math.min(settings.giveUpChecksMaxPerRun(), Math.max(settings.giveUpChecksPerRun(), needed));
    }

    /** Pass 2, first: the give-ups past their verification period, expired with no read. */
    private void expire(final RunLease lease, final Tally tally, final List<GiveUpCheckRow> rows, final Set<Key> seen) {
        int index = 0;
        try {
            // A store query that returned at or after the cutoff ends the run, its rows carried forward.
            cutOffIfPassed(lease);
            while (index < rows.size()) {
                stopIfAsked();
                final GiveUpCheckRow row = rows.get(index);
                seen.add(Key.from(row));
                if (store.expire(lease, row, observer)) {
                    tally.expired++;
                } else {
                    tally.carriedForward++;
                }
                index++;
            }
        } finally {
            // Whatever stopped the pass, the expiries not made are carried forward.
            tally.carriedForward += rows.size() - index;
        }
    }

    /**
     * Pass 2, then, and pass 4: reads the checks not met in the run. The store leaves out those past their
     * period; one it returned all the same is expired, not read.
     */
    private void checks(final RunLease lease, final Tally tally, final ExecutorService reads,
                        final List<GiveUpCheckRow> rows, final Set<Key> seen) {
        final List<GiveUpCheckRow> fresh = rows.stream().filter(row -> seen.add(Key.from(row))).toList();
        if (nanoTime.getAsLong() - lease.cutoffNanos() >= 0) {
            // The checks' query returned at or after the cutoff: every check it loaded is carried forward.
            tally.carriedForward += fresh.size();
            throw new RunCutOffException(NO_TIME_LEFT);
        }
        final List<GiveUpCheckRow> live = fresh.stream().filter(row -> !row.periodEnded()).toList();
        boolean expiriesDone = false;
        try {
            expire(lease, tally, fresh.stream().filter(GiveUpCheckRow::periodEnded).toList(), seen);
            expiriesDone = true;
        } finally {
            if (!expiriesDone) {
                // An expiry stopped the run before the live checks loaded with it were begun: carried forward.
                tally.carriedForward += live.size();
            }
        }
        window(lease, tally, reads, live, this::check);
    }

    /**
     * Reads the rows in order, at most {@code readsInFlight} at once, and acts on each as its read returns, on
     * the run's thread.
     */
    private <T extends HearingReadKey> void window(final RunLease lease, final Tally tally, final ExecutorService reads,
                                                   final List<T> rows, final Action<T> action) {
        final Deque<Pending<T>> window = new ArrayDeque<>();
        int next = 0;
        try {
            cutOffIfPassed(lease);
            while (next < rows.size() || !window.isEmpty()) {
                stopIfAsked();
                if (next < rows.size() && window.size() < settings.readsInFlight() && timeForRead(lease)) {
                    window.add(read(reads, lease, rows.get(next)));
                    next++;
                } else if (window.isEmpty()) {
                    tally.carriedForward += rows.size() - next;
                    next = rows.size();
                } else {
                    final Pending<T> head = window.peek();
                    final Optional<Reads> outcome = await(lease, head.outcome());
                    stopIfAsked();
                    if (outcome.isEmpty()) {
                        // Its worker found no time left for the read: the reads behind it, started later, find none.
                        throw new RunCutOffException(NO_TIME_LEFT);
                    }
                    counted(lease, tally, head.row(), outcome.get());
                    action.act(lease, tally, head.row(), outcome.get());
                    window.poll();
                }
            }
        } finally {
            // Whatever stopped the pass, the open reads and the rows not read are carried forward.
            tally.carriedForward += window.size() + rows.size() - next;
        }
    }

    /**
     * Submits the row's reads; its worker checks admission and the stop again just before the share read and,
     * with no time left or the run stopped, makes none. When the share read calls for the draft read (an
     * UNCONFIRMED row that is a resume or save-resend candidate, its day read not shared:
     * {@link ReconcileDecider#needsDraft}), the worker makes it next, once, after the same checks; with no time
     * left or the run stopped it is not made, and the run ends as cut off with the row carried forward.
     */
    private <T extends HearingReadKey> Pending<T> read(final ExecutorService reads, final RunLease lease, final T row) {
        return new Pending<>(row, reads.submit(() -> timeForRead(lease) && !stopping
                ? Optional.of(reads(lease, row)) : Optional.<Reads>empty()));
    }

    /** The share read and, when it calls for one, the draft read, on the read's worker. */
    private Reads reads(final RunLease lease, final HearingReadKey row) {
        final ReadOutcome share = reader.readShare(row);
        Reads made = new Reads(share, null, false);
        if (row instanceof UnconfirmedRow unconfirmed && decider.needsDraft(unconfirmed, share)) {
            made = timeForRead(lease) && !stopping ? new Reads(share, reader.readDraft(row), false)
                    : new Reads(share, null, true);
        }
        return made;
    }

    /**
     * Counts each read's failure or refusal once the run has looked for the cutoff: reads returned at or after it
     * end the run, counted only as carried forward and never acted on; so does a draft read its worker found no
     * time for.
     */
    private void counted(final RunLease lease, final Tally tally, final HearingReadKey row, final Reads reads) {
        cutOffIfPassed(lease);
        if (reads.draftMissed()) {
            throw new RunCutOffException(NO_TIME_LEFT);
        }
        counted(tally, row, reads.share());
        if (reads.draft() != null) {
            counted(tally, row, reads.draft());
        }
    }

    /** Counts one read's failure or refusal. */
    private static void counted(final Tally tally, final HearingReadKey row, final ReadOutcome outcome) {
        // FR-012: on an ALL_TARGETS_SHARED_PENDING park a refused read is a failed read, and counted as one.
        if (outcome instanceof ReadOutcome.Failed || outcome instanceof ReadOutcome.Refused
                && row instanceof UnconfirmedRow unconfirmed && unconfirmed.park() == Park.ALL_TARGETS_SHARED_PENDING) {
            tally.readsFailed++;
        } else if (outcome instanceof ReadOutcome.Refused) {
            tally.readsRefused++;
        }
    }

    /** A give-up check read: decided, then written; CORRECTED through its correction, any other through its record. */
    private void check(final RunLease lease, final Tally tally, final GiveUpCheckRow row, final Reads reads) {
        tally.checksMade++;
        if (!(decider.check(row, reads.share()) instanceof RowDecision.CheckOutcome result)) {
            throw new IllegalStateException("A give-up check decided no check outcome");
        }
        final boolean written = result.check() == GiveUpCheck.CORRECTED
                ? store.correct(lease, row, result, observer) : store.recordCheck(lease, row, result, observer);
        if (written && result.check() == GiveUpCheck.CORRECTED) {
            tally.corrected++;
        } else if (written && result.check() == GiveUpCheck.VERIFIED) {
            tally.verified++;
        } else if (!written) {
            tally.carriedForward++;
        }
    }

    private void act(final RunLease lease, final Tally tally, final UnconfirmedRow row, final Reads reads) {
        if (row.templateLineCount() == null) {
            // Left unchanged, undecided and counted, and named once a run so the row stuck on it is seen.
            LOGGER.error("Reconcile row left unchanged: the stored batch template is not a JSON array: batch={}, "
                    + "column=bulk_resulting.template", row.bulkRef().logRef());
            tally.carriedForward++;
        } else {
            final RowDecision decision = reads.draft() == null ? decider.decide(row, reads.share())
                    : decider.decide(row, reads.share(), reads.draft());
            final String settled = settledStatus(decision);
            if (settled != null) {
                settle(lease, tally, row, decision, settled);
            } else if (decision instanceof RowDecision.GiveUp giveUp) {
                giveUp(lease, tally, row, giveUp);
            } else if (decision instanceof RowDecision.Resume resume) {
                resumed(store.resume(lease, row, resume), tally);
            } else if (decision instanceof RowDecision.SaveResend) {
                resent(store.resendSave(lease, row), tally);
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

    /** Writes a give-up: counted verified or not, or carried forward when another writer won. */
    private void giveUp(final RunLease lease, final Tally tally, final UnconfirmedRow row,
                        final RowDecision.GiveUp giveUp) {
        final boolean written = store.giveUp(lease, row, giveUp, observer);
        if (written && giveUp.check() == GiveUpCheck.VERIFIED) {
            tally.givenUpVerified++;
        } else if (written) {
            tally.givenUpUnverified++;
        } else {
            tally.carriedForward++;
        }
    }

    /** Counts a resume written, or carries the row forward when another writer won. */
    private static void resumed(final boolean written, final Tally tally) {
        if (written) {
            tally.resumed++;
        } else {
            tally.carriedForward++;
        }
    }

    /** Counts a save resend written, or carries the row forward when another writer won. */
    private static void resent(final boolean written, final Tally tally) {
        if (written) {
            tally.savesResent++;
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

    /** Pass 4: with time left, further checks not already met in this run. */
    private void furtherChecks(final RunLease lease, final Tally tally, final ExecutorService reads,
                               final Set<Key> seen) {
        stopIfAsked();
        if (timeForRead(lease)) {
            checks(lease, tally, reads, store.giveUpChecks(lease.lockedAt(), settings.giveUpChecksMaxPerRun()), seen);
        }
    }

    /** A read starts only while its connect and read timeouts fit before the cutoff. */
    private boolean timeForRead(final RunLease lease) {
        return lease.cutoffNanos() - nanoTime.getAsLong()
                >= settings.connectTimeout().plus(settings.readTimeout()).toNanos();
    }

    /**
     * Waits for a read no longer than the time left to the cutoff, in slices of at most
     * {@link #WAIT_SLICE_NANOS}, looking for a stop before each: empty when its worker made no read (no time
     * left, or the run stopped); the
     * run cut off when the cutoff passes first or the run is stopped (a read that failed after either
     * included), or interrupted (the task scheduler
     * closing), the interrupt kept for the caller. The time left shrinks by each slice
     * waited, and never stays above what the monotonic clock shows.
     */
    private Optional<Reads> await(final RunLease lease, final Future<Optional<Reads>> outcome) {
        long left = lease.cutoffNanos() - nanoTime.getAsLong();
        while (true) {
            if (left <= 0) {
                throw new RunCutOffException(NO_TIME_LEFT);
            }
            stopIfAsked();
            final long slice = Math.min(left, WAIT_SLICE_NANOS);
            try {
                return outcome.get(slice, TimeUnit.NANOSECONDS);
            } catch (final TimeoutException notYet) {
                left = Math.min(left - slice, lease.cutoffNanos() - nanoTime.getAsLong());
            } catch (final InterruptedException interrupted) {
                // Only the task scheduler interrupts a run, as it closes: a stop, not a failure.
                Thread.currentThread().interrupt();
                throw new RunCutOffException(STOPPED, interrupted);
            } catch (final ExecutionException failed) {
                // A read that failed after the cutoff or a stop is abandoned, as one returned then would be.
                cutOffIfPassed(lease);
                stopIfAsked();
                throw readFailure(failed);
            }
        }
    }

    /** Ends the run as cut off once the cutoff has passed on the monotonic clock. */
    private void cutOffIfPassed(final RunLease lease) {
        if (nanoTime.getAsLong() - lease.cutoffNanos() >= 0) {
            throw new RunCutOffException(NO_TIME_LEFT);
        }
    }

    /** A read's own failure, thrown on: unchecked as it was thrown, a checked one wrapped. */
    private static RuntimeException readFailure(final ExecutionException failed) {
        return failed.getCause() instanceof RuntimeException runtime ? runtime
                : new IllegalStateException("A reconcile read failed", failed.getCause());
    }

    /**
     * A read under way: empty once done when its worker found no time left and made no read.
     *
     * @param <T> the row read
     */
    private record Pending<T>(T row, Future<Optional<Reads>> outcome) {
    }

    /**
     * A row's reads in a run: the share read, and the draft read when the share read called for one.
     *
     * @param share       the share read
     * @param draft       the draft read, or null when none was made
     * @param draftMissed whether the share read called for a draft read its worker found no time for
     */
    private record Reads(ReadOutcome share, ReadOutcome draft, boolean draftMissed) {
    }

    /**
     * What a pass does with a row once its read has returned.
     *
     * @param <T> the row read
     */
    @FunctionalInterface
    private interface Action<T> {
        void act(RunLease lease, Tally tally, T row, Reads reads);
    }

    /**
     * How a run ended, for its run line.
     *
     * @param outcome how it ended
     * @param cause   a failed run's cause ({@code sqlState}): the SQLSTATE of its failed change, or of a failure
     *                escaping the run outside a fenced change; {@code unknown} when that is not shaped as one, a
     *                fenced change's failure carried none, or the classifier failed; {@code none} when a failure
     *                escaping the run carries none; null when it did not fail
     */
    private record Ended(RunOutcome outcome, String cause) {
    }

    /** A row's identity within a run. */
    private record Key(UUID bulkId, UUID hearingId) {

        private static Key from(final HearingReadKey row) {
            return new Key(row.bulkId(), row.hearingId());
        }
    }

    /** The run's counts as they grow, on the run's thread only. */
    private static final class Tally {

        private final Map<String, Integer> settled = new HashMap<>();
        private int resumed;
        private int savesResent;
        private int givenUpVerified;
        private int givenUpUnverified;
        private int checksMade;
        private int verified;
        private int corrected;
        private int expired;
        private int carriedForward;
        private int slotsFreed;
        private int readsFailed;
        private int readsRefused;

        private RunCounts counts() {
            return new RunCounts(settled, resumed, savesResent, givenUpVerified, givenUpUnverified, checksMade, verified, corrected,
                    expired, carriedForward, slotsFreed, readsFailed, readsRefused);
        }
    }
}

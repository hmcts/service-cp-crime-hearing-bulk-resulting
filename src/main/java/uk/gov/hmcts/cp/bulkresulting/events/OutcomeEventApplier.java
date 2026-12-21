package uk.gov.hmcts.cp.bulkresulting.events;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingQueries;

/**
 * Applies a kept event: judges it against the row and writes by compare-and-set; a lost
 * compare-and-set is judged again from a fresh read, up to five times, then counted as a failed
 * application (FR-009). Any failure of the application is counted in a separate transaction; a
 * failure of that count is thrown.
 *
 * <p>A STATE "207" that needs the day's shared results (rule 8, FR-018) is claimed, read once through
 * 004's {@link HearingQueries} as the batch's submitter with no transaction open, and recorded under the
 * claim; a lost recording is judged again with the same answer, never read again.</p>
 */
public class OutcomeEventApplier {

    private static final Logger LOGGER = LoggerFactory.getLogger(OutcomeEventApplier.class);
    private static final int MAX_JUDGEMENTS = 5;
    private static final String COUNTED_AS_FAILED = "Kept event application counted as failed: event={}, state={}";

    private final OutcomeTransactions transactions;
    private final KeptEventStore store;
    private final OutcomeEventObserver observer;
    private final HearingQueries queries;

    /**
     * Creates the applier.
     *
     * @param transactions the applying transactions
     * @param store        the kept events, for the failure count
     * @param observer     the telemetry hook, told of each lost compare-and-set
     * @param queries      hearing's queries, as the submitter, for the STATE "207" read
     */
    public OutcomeEventApplier(final OutcomeTransactions transactions, final KeptEventStore store,
                               final OutcomeEventObserver observer, final HearingQueries queries) {
        this.transactions = transactions;
        this.store = store;
        this.observer = observer;
        this.queries = queries;
    }

    /**
     * Applies one kept event.
     *
     * @param key the event
     */
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    public void apply(final KeptEventKey key) {
        boolean settled = false;
        final AtomicReference<UUID> claimHeld = new AtomicReference<>();
        try {
            settled = judgeUpToTheLimit(key, claimHeld);
        } catch (final RuntimeException failed) {
            LOGGER.warn("Kept event application failed: event={}, cause={}", key.eventName(),
                    failed.getClass().getSimpleName());
        }
        if (!settled && Thread.currentThread().isInterrupted()) {
            // Stopping: nothing more is tried or counted; the event stays RECEIVED for the sweep.
            LOGGER.info("Kept event application interrupted, left for the sweep: event={}", key.eventName());
        } else if (!settled) {
            final String state = store.countFailure(key, Optional.ofNullable(claimHeld.get()));
            if (KeptEventStore.NOT_COUNTED.equals(state)) {
                // Another application holds the event (a live read claim): its outcome is that one's.
                LOGGER.info("Kept event failure not counted, another application holds it: event={}",
                        key.eventName());
            } else if (KeptEventStore.SETTLED.equals(state)) {
                // Another application settled the event meanwhile: there is no failure of it left to count.
                LOGGER.info("Kept event failure not counted, the event is already settled: event={}", key.eventName());
            } else if (KeptEventState.ERROR.name().equals(state)) {
                // The store has written the one WARN line about an event made ERROR (FR-010).
                LOGGER.info(COUNTED_AS_FAILED, key.eventName(), state);
            } else {
                LOGGER.warn(COUNTED_AS_FAILED, key.eventName(), state);
            }
        }
    }

    /**
     * Up to five judgements; once the 207 read is made, each further one records with its answer. The
     * read claim's token, once taken, is left in {@code claimHeld} for the failure count. An interrupt
     * (the workers stopping) ends the judgements unsettled: none is begun after it, no claim is taken and
     * a read's answer is not recorded, so the event stays RECEIVED and its claim, if taken, expires for
     * the sweep.
     */
    private boolean judgeUpToTheLimit(final KeptEventKey key, final AtomicReference<UUID> claimHeld) {
        final AtomicReference<Recording> recording = new AtomicReference<>();
        boolean settled = false;
        for (int judgement = 1; judgement <= MAX_JUDGEMENTS && !settled && !stopping(); judgement++) {
            final Recording answered = recording.get();
            final Optional<OutcomeTransactions.Result> result = answered == null
                    ? judgeOrRead(key, claimHeld, recording) : Optional.of(recordAnswer(key, answered));
            if (result.isPresent()) {
                settled = result.get() != OutcomeTransactions.Result.LOST;
                if (!settled) {
                    observer.writeLost();
                }
            }
        }
        return settled;
    }

    /** One judgement and, when it needs the 207 read, the claim, the read and the recording; empty once stopping. */
    private Optional<OutcomeTransactions.Result> judgeOrRead(final KeptEventKey key,
                                                             final AtomicReference<UUID> claimHeld,
                                                             final AtomicReference<Recording> recording) {
        final OutcomeTransactions.Result judged = transactions.applyOnce(key, OutcomeRules::judge);
        Optional<OutcomeTransactions.Result> result = Optional.of(judged);
        if (judged == OutcomeTransactions.Result.NEEDS_READ) {
            result = stopping() ? Optional.empty() : claimReadAndRecord(key, claimHeld, recording);
        }
        return result;
    }

    /**
     * The claim, the read under it and the recording of its answer; a refused claim is judged again. A read
     * the interrupt ended (an answer of {@code Unavailable} made by the interrupt, not by hearing) is not
     * recorded: empty.
     */
    private Optional<OutcomeTransactions.Result> claimReadAndRecord(final KeptEventKey key,
                                                                    final AtomicReference<UUID> claimHeld,
                                                                    final AtomicReference<Recording> recording) {
        final Optional<SharedReadClaim> claim = transactions.claimForRead(key);
        final Optional<OutcomeTransactions.Result> result;
        if (claim.isPresent()) {
            claimHeld.set(claim.get().token());
            final Recording read = read(claim.get());
            recording.set(read);
            result = stopping() ? Optional.empty() : Optional.of(recordAnswer(key, read));
        } else {
            result = Optional.of(judgedAgainUnclaimed(key));
        }
        return result;
    }

    private static boolean stopping() {
        return Thread.currentThread().isInterrupted();
    }

    /**
     * No claim was taken: the row may have settled since the event was judged (no read needed then), or
     * another application holds the claim. Judged again, once only; anything but an applied change (a 207
     * that still needs the read, an event another application holds, a row that moved again) is left as
     * it is for that application or the sweep: settled here, nothing counted, no lost write reported.
     */
    private OutcomeTransactions.Result judgedAgainUnclaimed(final KeptEventKey key) {
        final OutcomeTransactions.Result again = transactions.applyOnce(key, OutcomeRules::judge);
        return again == OutcomeTransactions.Result.DONE ? again : OutcomeTransactions.Result.SKIPPED;
    }

    /** The read, as the submitter, with no transaction open (consumed-apis.md: one call per application). */
    private Recording read(final SharedReadClaim claim) {
        return new Recording(claim.token(), queries.shareResult(claim.hearingId(), claim.hearingDay(),
                claim.submitterId()));
    }

    private OutcomeTransactions.Result recordAnswer(final KeptEventKey key, final Recording recording) {
        return transactions.recordWithAnswer(key, recording.token(),
                (event, row) -> OutcomeRules.judgeWithSharedRead(event, row, recording.answer()));
    }

    /** A claim's token and the answer read under it. */
    private record Recording(UUID token, QueryResult<List<ShareLine>> answer) {
    }
}

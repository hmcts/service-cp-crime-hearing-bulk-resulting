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
     * read claim's token, once taken, is left in {@code claimHeld} for the failure count.
     */
    private boolean judgeUpToTheLimit(final KeptEventKey key, final AtomicReference<UUID> claimHeld) {
        Optional<Recording> recording = Optional.empty();
        boolean settled = false;
        for (int judgement = 1; judgement <= MAX_JUDGEMENTS && !settled && !Thread.currentThread().isInterrupted();
             judgement++) {
            OutcomeTransactions.Result result;
            if (recording.isPresent()) {
                result = recordAnswer(key, recording.get());
            } else {
                result = transactions.applyOnce(key, OutcomeRules::judge);
                if (result == OutcomeTransactions.Result.NEEDS_READ) {
                    recording = transactions.claimForRead(key).map(claim -> {
                        claimHeld.set(claim.token());
                        return read(claim);
                    });
                    result = recording.isPresent() ? recordAnswer(key, recording.get()) : judgedAgainUnclaimed(key);
                }
            }
            settled = result != OutcomeTransactions.Result.LOST;
            if (!settled) {
                observer.writeLost();
            }
        }
        return settled;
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

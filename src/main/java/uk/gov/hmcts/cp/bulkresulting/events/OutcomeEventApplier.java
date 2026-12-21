package uk.gov.hmcts.cp.bulkresulting.events;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingQueries;

/**
 * Applies a kept event: judges it against the row and writes by compare-and-set; a lost
 * compare-and-set is judged again from a fresh read, up to five times, then counted as a failed
 * application (FR-009). Any failure of the application is counted in a separate transaction; a
 * failure of that count is thrown.
 */
public class OutcomeEventApplier {

    private static final Logger LOGGER = LoggerFactory.getLogger(OutcomeEventApplier.class);
    private static final int MAX_JUDGEMENTS = 5;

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
        try {
            for (int judgement = 1; judgement <= MAX_JUDGEMENTS && !settled; judgement++) {
                settled = transactions.applyOnce(key, OutcomeRules::judge) != OutcomeTransactions.Result.LOST;
                if (!settled) {
                    observer.writeLost();
                }
            }
        } catch (final RuntimeException failed) {
            LOGGER.warn("Kept event application failed: event={}, cause={}", key.eventName(),
                    failed.getClass().getSimpleName());
        }
        if (!settled) {
            final String state = store.countFailure(key);
            LOGGER.warn("Kept event application counted as failed: event={}, state={}", key.eventName(), state);
        }
    }
}

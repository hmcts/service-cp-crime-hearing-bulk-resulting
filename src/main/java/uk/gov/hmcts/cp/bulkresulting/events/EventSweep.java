package uk.gov.hmcts.cp.bulkresulting.events;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;

/**
 * Applies the due RECEIVED kept events again (FR-009): those waiting on their command, those whose
 * application failed, and those whose rules are not built yet. Scheduled by the events
 * configuration every sweep interval, on a scheduler of its own. An event whose application throws
 * (its failure count included) is logged, sanitised, and left for the next sweep; the events after it
 * are still applied. An interrupt (the sweep's scheduler stopping) ends the sweep before its next event.
 */
public class EventSweep {

    private static final Logger LOGGER = LoggerFactory.getLogger(EventSweep.class);

    private final KeptEventStore store;
    private final OutcomeEventApplier applier;
    private final int batchSize;

    /**
     * Creates the sweep.
     *
     * @param store     the kept events
     * @param applier   the applier
     * @param batchSize the most events per sweep
     */
    public EventSweep(final KeptEventStore store, final OutcomeEventApplier applier, final int batchSize) {
        this.store = store;
        this.applier = applier;
        this.batchSize = batchSize;
    }

    /**
     * One sweep.
     *
     * @return how many events were taken
     */
    public int sweep() {
        final List<KeptEventKey> due = store.due(batchSize);
        for (final KeptEventKey key : due) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            applyLogged(key);
        }
        return due.size();
    }

    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private void applyLogged(final KeptEventKey key) {
        try {
            applier.apply(key);
        } catch (final RuntimeException failed) {
            // Never the message or the stack trace: either can quote stored or received data (FR-025).
            LOGGER.warn("Kept event application stopped in the sweep, left for the next: event={}, cause={}",
                    key.eventName(), failed.getClass().getSimpleName());
        }
    }
}

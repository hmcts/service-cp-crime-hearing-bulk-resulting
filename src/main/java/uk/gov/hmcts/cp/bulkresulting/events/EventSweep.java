package uk.gov.hmcts.cp.bulkresulting.events;

import java.util.List;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;

/**
 * Applies the due RECEIVED kept events again (FR-009): those waiting on their command, those whose
 * application failed, and those whose rules are not built yet. Scheduled by the events
 * configuration every sweep interval.
 */
public class EventSweep {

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
        due.forEach(applier::apply);
        return due.size();
    }
}

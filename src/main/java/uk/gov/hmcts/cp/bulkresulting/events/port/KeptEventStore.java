package uk.gov.hmcts.cp.bulkresulting.events.port;

import java.util.List;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEvent;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEventKey;

/** The kept events. */
public interface KeptEventStore {

    /**
     * Keeps an event RECEIVED, or ERROR with a reason when it failed the receipt checks; a redelivery
     * or replay finds the key and changes nothing.
     *
     * @param event       the event
     * @param errorReason the receipt ERROR reason, or null
     * @return true when the event was kept now, false when it was already kept
     */
    boolean keep(KeptEvent event, String errorReason);

    /**
     * Counts a failed application in its own transaction (FR-009): RECEIVED {@code APPLY_FAILED},
     * due one sweep interval on, or ERROR {@code FAILED_REPEATEDLY} at the limit.
     *
     * @param key the event
     * @return the state the event is left in
     */
    String countFailure(KeptEventKey key);

    /**
     * The due RECEIVED events, oldest due first.
     *
     * @param limit the most to return
     * @return their keys
     */
    List<KeptEventKey> due(int limit);
}

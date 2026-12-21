package uk.gov.hmcts.cp.bulkresulting.events.port;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEvent;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEventKey;

/** The kept events. */
public interface KeptEventStore {

    /** What {@link #countFailure} answers when it counted nothing because another application holds the event. */
    String NOT_COUNTED = "NOT_COUNTED";

    /** What {@link #countFailure} answers when it counted nothing because the event is no longer RECEIVED. */
    String SETTLED = "SETTLED";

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
     * due one sweep interval on, or ERROR {@code FAILED_REPEATEDLY} at the limit. It counts only while
     * the application still holds the event: with a read claim token, only while the event holds that
     * token; with none, only while the event is due (no live read claim, and no wait or back-off another
     * application wrote since). Otherwise another application holds the event and nothing is changed.
     *
     * @param key        the event
     * @param claimToken the read claim token the failed application held, if any
     * @return the state the event is left in; {@link #NOT_COUNTED} when another application holds it,
     *     or {@link #SETTLED} when it is no longer RECEIVED
     */
    String countFailure(KeptEventKey key, Optional<UUID> claimToken);

    /**
     * The due RECEIVED events, oldest due first.
     *
     * @param limit the most to return
     * @return their keys
     */
    List<KeptEventKey> due(int limit);
}

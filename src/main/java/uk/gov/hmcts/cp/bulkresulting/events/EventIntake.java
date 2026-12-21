package uk.gov.hmcts.cp.bulkresulting.events;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import uk.gov.hmcts.cp.bulkresulting.events.port.IntakeLookup;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;

/**
 * Takes each received event (FR-004, FR-005, FR-007): a foreign correlation id is dropped with no read
 * of stored state and no log at INFO or above; a bulk one is looked up once and kept only when it
 * names a batch not refused at submit, a row of it and the batch's date, then applied.
 */
public class EventIntake {

    /** The value told to the observer for any event name outside the six, so the value stays bounded. */
    public static final String OTHER_EVENT = "other";

    private final IntakeLookup lookup;
    private final KeptEventStore store;
    private final OutcomeEventApplier applier;
    private final OutcomeEventObserver observer;
    private final Clock clock;

    /**
     * Creates the intake.
     *
     * @param lookup   the one read
     * @param store    the kept events
     * @param applier  applies a kept event
     * @param observer the telemetry hook, told of each message taken
     * @param clock    this instance's clock, for the event's lag
     */
    public EventIntake(final IntakeLookup lookup, final KeptEventStore store, final OutcomeEventApplier applier,
                       final OutcomeEventObserver observer, final Clock clock) {
        this.lookup = lookup;
        this.store = store;
        this.applier = applier;
        this.observer = observer;
        this.clock = clock;
    }

    /**
     * Takes one event. Returns once the event is kept (or dropped); a failure to keep it is thrown, so
     * the message is redelivered. A failure to apply it is counted and left to the sweep.
     *
     * @param event the event
     * @return true when it was kept now
     */
    public boolean accept(final ReceivedEvent event) {
        final Optional<OutcomeEventName> name = OutcomeEventName.fromWireName(event.eventName());
        final Optional<CorrelationId> id = CorrelationId.parse(event.correlationId());
        boolean kept = false;
        if (name.isPresent() && id.isPresent() && lookup.keeps(id.get().bulkId(), id.get().hearingId(), id.get().hearingDay())) {
            final String error = OutcomeRules.receiptCheck(name.get(), id.get(), event.payload()).orElse(null);
            kept = store.keep(new KeptEvent(event.eventId(), name.get(), id.get(), event.payload()), error);
            if (kept && error == null) {
                applier.apply(new KeptEventKey(event.eventId(), event.eventName()));
            }
        }
        observer.messageReceived(name.map(OutcomeEventName::wireName).orElse(OTHER_EVENT), kept,
                event.createdAt() == null ? null : Duration.between(event.createdAt(), clock.instant()));
        return kept;
    }
}

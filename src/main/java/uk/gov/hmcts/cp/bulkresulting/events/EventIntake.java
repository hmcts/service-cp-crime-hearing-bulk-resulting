package uk.gov.hmcts.cp.bulkresulting.events;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.events.port.IntakeLookup;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;

/**
 * Takes each received event (FR-004, FR-005, FR-007): a foreign correlation id is dropped with no read
 * of stored state and no log at INFO or above; a bulk one is looked up once and kept only when it
 * names a batch not refused at submit, a row of it and the batch's date. Once its receipt has committed
 * with no receipt error, the kept event is handed to the applier's executor, off the caller's thread;
 * an event the executor does not take stays RECEIVED and due, and the sweep applies it (FR-009).
 */
public class EventIntake {

    /** The value told to the observer for any event name outside the six, so the value stays bounded. */
    public static final String OTHER_EVENT = "other";

    /** The least time between two WARN lines about events left for the sweep; the rest are DEBUG. */
    /* default */ static final Duration BUSY_WARNING_INTERVAL = Duration.ofMinutes(1);

    private static final Logger LOGGER = LoggerFactory.getLogger(EventIntake.class);

    private final IntakeLookup lookup;
    private final KeptEventStore store;
    private final OutcomeEventApplier applier;
    private final OutcomeEventObserver observer;
    private final Clock clock;
    private final Executor applierExecutor;
    private final AtomicReference<Instant> lastBusyWarning = new AtomicReference<>();

    /**
     * Creates the intake.
     *
     * @param lookup          the one read
     * @param store           the kept events
     * @param applier         applies a kept event
     * @param observer        the telemetry hook, told of each message taken
     * @param clock           this instance's clock, for the event's lag
     * @param applierExecutor runs each kept event's application; it may refuse one (full or stopping)
     */
    public EventIntake(final IntakeLookup lookup, final KeptEventStore store, final OutcomeEventApplier applier,
                       final OutcomeEventObserver observer, final Clock clock, final Executor applierExecutor) {
        this.lookup = lookup;
        this.store = store;
        this.applier = applier;
        this.observer = observer;
        this.clock = clock;
        this.applierExecutor = applierExecutor;
    }

    /**
     * Takes one event. Returns once the event is kept (or dropped) and, when kept with no receipt
     * error, handed to the applier's executor; a failure to keep it is thrown, so the message is
     * redelivered. The application itself is not awaited: a failure of it is counted and left to the
     * sweep, and an event the executor refuses is left to the sweep.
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
                handOff(new KeptEventKey(event.eventId(), event.eventName()));
            }
        }
        observer.messageReceived(name.map(OutcomeEventName::wireName).orElse(OTHER_EVENT), kept,
                event.createdAt() == null ? null : Duration.between(event.createdAt(), clock.instant()));
        return kept;
    }

    private void handOff(final KeptEventKey key) {
        try {
            applierExecutor.execute(() -> applyLogged(key));
        } catch (final RejectedExecutionException refused) {
            // The event stays RECEIVED and due: the sweep applies it.
            final Instant now = clock.instant();
            final Instant last = lastBusyWarning.get();
            if ((last == null || !now.isBefore(last.plus(BUSY_WARNING_INTERVAL)))
                    && lastBusyWarning.compareAndSet(last, now)) {
                LOGGER.warn("Kept event left for the sweep, the applier took no more: event={}", key.eventName());
            } else {
                LOGGER.debug("Kept event left for the sweep, the applier took no more: event={}", key.eventName());
            }
        }
    }

    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private void applyLogged(final KeptEventKey key) {
        try {
            applier.apply(key);
        } catch (final RuntimeException failed) {
            // Never the message or the stack trace: either can quote stored or received data (FR-025).
            LOGGER.warn("Kept event application stopped, left for the sweep: event={}, cause={}", key.eventName(),
                    failed.getClass().getSimpleName());
        }
    }
}

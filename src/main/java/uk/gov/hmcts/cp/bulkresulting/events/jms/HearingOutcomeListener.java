package uk.gov.hmcts.cp.bulkresulting.events.jms;

import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.TextMessage;
import java.time.Duration;
import org.springframework.jms.annotation.JmsListener;
import uk.gov.hmcts.cp.bulkresulting.events.EventIntake;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpTerminationPoints;
import uk.gov.hmcts.cp.bulkresulting.events.port.TerminationPoints;

/**
 * The listener on hearing's public events: one shared durable subscription, no client id, selected
 * by event name (005 contracts/hearing-public-events.md). A message is acknowledged when this returns,
 * after the kept event is committed; a failure to keep it pauses, then is thrown, so the broker
 * redelivers it.
 */
public class HearingOutcomeListener {

    /** The topic. */
    public static final String DESTINATION = "public.event";
    /** The fixed subscription name; renaming it abandons every message waiting on the old one. */
    public static final String SUBSCRIPTION = "bulkresulting-service.hearing-outcomes";
    /** The fixed selector. */
    public static final String SELECTOR = "CPPNAME IN ('public.hearing.draft-result-saved', "
            + "'public.hearing.defendant-attendance-updated', 'public.events.hearing.hearing-resulted-success', "
            + "'public.hearing.manage-results-failed', 'public.hearing.share-results-failed', "
            + "'public.hearing.results-validation-failed')";

    private final EventIntake intake;
    private final RedeliveryPause pause;
    private final TerminationPoints terminationPoints;

    /**
     * Creates the listener, with no termination points.
     *
     * @param intake the intake
     * @param pause  the pause before a rethrow
     */
    public HearingOutcomeListener(final EventIntake intake, final RedeliveryPause pause) {
        this(intake, pause, new NoOpTerminationPoints());
    }

    /**
     * Creates the listener.
     *
     * @param intake            the intake
     * @param pause             the pause before a rethrow
     * @param terminationPoints told once an event is taken and before its message is acknowledged
     */
    public HearingOutcomeListener(final EventIntake intake, final RedeliveryPause pause,
                                  final TerminationPoints terminationPoints) {
        this.intake = intake;
        this.pause = pause;
        this.terminationPoints = terminationPoints;
    }

    /**
     * Takes one message.
     *
     * @param message the message
     * @throws JMSException when the message cannot be read
     */
    @JmsListener(id = "hearingOutcomes", destination = DESTINATION, subscription = SUBSCRIPTION, selector = SELECTOR,
            containerFactory = "publicEventsContainerFactory")
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    public void onMessage(final Message message) throws JMSException {
        final String eventName = message.getStringProperty("CPPNAME");
        if (!(message instanceof TextMessage text)) {
            throw new ListenerFailureException(eventName, new UnreadableEnvelopeException("The message is not text"));
        }
        try {
            intake.accept(EnvelopeReader.read(text.getText()));
        } catch (final RuntimeException notKept) {
            pause.before(message.getIntProperty("JMSXDeliveryCount"));
            throw new ListenerFailureException(eventName, notKept);
        }
        terminationPoints.reached(TerminationPoints.Point.AFTER_RECEIPT_BEFORE_ACKNOWLEDGEMENT);
    }

    /** Waits min(2^deliveryCount s, cap) before a failed message is thrown back to the broker. */
    public static class RedeliveryPause {

        private static final int MAX_SHIFT = 30;

        private final Duration cap;

        /**
         * Creates the pause.
         *
         * @param cap the longest pause
         */
        public RedeliveryPause(final Duration cap) {
            this.cap = cap;
        }

        /**
         * The pause for a delivery.
         *
         * @param deliveryCount the delivery, from 1
         * @return the pause
         */
        public Duration pauseFor(final int deliveryCount) {
            final long seconds = 1L << Math.min(Math.max(deliveryCount, 0), MAX_SHIFT);
            final Duration pause = Duration.ofSeconds(seconds);
            return pause.compareTo(cap) > 0 ? cap : pause;
        }

        /* default */ void before(final int deliveryCount) {
            try {
                Thread.sleep(pauseFor(deliveryCount));
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}

package uk.gov.hmcts.cp.bulkresulting.events.port;

import java.time.Duration;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.StatusChange;

/**
 * The outcome events' telemetry hook (005 plan.md, Measurement seam with 007; 007 hook-calls.md).
 * Every method has a no-op default; 005's bean is {@link NoOpOutcomeEventObserver} and 007 supplies
 * its own. A call made in a transaction is made after the change it reports and before the commit;
 * the bean acts on it only once committed. Arguments are identifiers and bounded values only, never
 * a correlation id as received, a person's id or name, or a body.
 */
public interface OutcomeEventObserver {

    /**
     * Once per message the intake has taken, whether kept or dropped.
     *
     * @param eventName one of the six event names, or {@code other} for any other name received
     * @param kept      whether the event was kept now
     * @param lag       this instance's clock minus the event's {@code _metadata.createdAt}, or null when
     *                  that time is absent or unreadable
     */
    default void messageReceived(final String eventName, final boolean kept, final Duration lag) {
        // No-op by default.
    }

    /** When an application's compare-and-set finds the row changed, so its write is lost. */
    default void writeLost() {
        // No-op by default.
    }

    /**
     * In every final change's transaction, after the row's compare-and-set.
     *
     * @param change    the change
     * @param errorType hearing's error type, only for a mapped pair, or null
     * @param errorCode hearing's error code, only for a mapped pair, or null
     */
    default void finalChange(final StatusChange change, final String errorType, final String errorCode) {
        // No-op by default.
    }

    /**
     * In the transaction of a success recorded on a row that was not IN_PROGRESS.
     *
     * @param change the change, from the status it replaced
     */
    default void lateSuccess(final StatusChange change) {
        // No-op by default.
    }

    /**
     * In the transaction of every move to UNCONFIRMED this feature makes.
     *
     * @param change the change
     */
    default void parked(final StatusChange change) {
        // No-op by default.
    }

    /**
     * In the transaction of every confirmation.
     *
     * @param step      the step confirmed
     * @param sinceSent the time since the step started, from the row's {@code step_started_at} read
     *                  before the change, or null when it was not set
     */
    default void confirmationApplied(final Step step, final Duration sinceSent) {
        // No-op by default.
    }
}

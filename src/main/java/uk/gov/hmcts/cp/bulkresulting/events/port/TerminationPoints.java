package uk.gov.hmcts.cp.bulkresulting.events.port;

/**
 * The named points at which an instance can stop while receiving or applying an event (005 plan.md,
 * Termination points). The adapters tell this hook as each point is reached; production's bean is
 * {@link NoOpTerminationPoints}, which does nothing. The resilience suite supplies its own bean, which
 * stops the instance at the point it names, to show the event is applied exactly once after a restart
 * (User Story 4 scenario 6, SC-003). Nothing is passed but the point: no identifier, payload or body.
 */
public interface TerminationPoints {

    /** The points, in the order an event meets them. */
    enum Point {
        /** The kept event written, its transaction not yet committed. */
        BEFORE_RECEIPT_COMMIT,
        /** The receipt committed (and applied, when applied inline), the message not yet acknowledged. */
        AFTER_RECEIPT_BEFORE_ACKNOWLEDGEMENT,
        /** An application's writes made, its transaction not yet committed. */
        DURING_APPLICATION,
        /**
         * The STATE "207" read answered and its recording's row read, its compare-and-set not yet made. A
         * pause point for tests only (a row moved here loses the compare-and-set); not a stopping point.
         */
        BEFORE_RECORDING_COMPARE_AND_SET,
        /** The STATE "207" read answered and its recording's writes made, not yet committed. */
        AFTER_SHARED_READ,
        /** An application committed, nothing after it done. */
        AFTER_APPLICATION_COMMIT,
        /** A failed application rolled back, its failure not yet counted. */
        BEFORE_FAILURE_COUNT
    }

    /**
     * Called as a point is reached.
     *
     * @param point the point
     */
    default void reached(final Point point) {
        // No-op by default.
    }
}

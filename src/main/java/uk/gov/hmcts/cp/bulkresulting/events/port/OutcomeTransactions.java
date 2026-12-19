package uk.gov.hmcts.cp.bulkresulting.events.port;

import java.util.function.BiFunction;
import uk.gov.hmcts.cp.bulkresulting.events.Decision;
import uk.gov.hmcts.cp.bulkresulting.events.HearingRowState;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEvent;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEventKey;

/**
 * One application of a kept event, in one transaction: lock the kept event, read the row, judge,
 * write by compare-and-set and record the event's new state (005 data-model, Effects of a change).
 */
public interface OutcomeTransactions {

    /** How one application ended. */
    enum Result {
        /** The event left RECEIVED, or was judged to wait. */
        DONE,
        /** The row's compare-and-set was lost; nothing was written. Judge again. */
        LOST,
        /** The event is not RECEIVED, or another application holds it. */
        SKIPPED
    }

    /**
     * Applies the event once.
     *
     * @param key   the event
     * @param judge the rules
     * @return how it ended
     */
    Result applyOnce(KeptEventKey key, BiFunction<KeptEvent, HearingRowState, Decision> judge);
}

package uk.gov.hmcts.cp.bulkresulting.events.port;

import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import uk.gov.hmcts.cp.bulkresulting.events.Decision;
import uk.gov.hmcts.cp.bulkresulting.events.HearingRowState;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEvent;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEventKey;
import uk.gov.hmcts.cp.bulkresulting.events.SharedReadClaim;

/**
 * One application of a kept event, in one transaction: lock the kept event, read the row, judge,
 * write by compare-and-set and record the event's new state (005 data-model, Effects of a change).
 * A STATE "207" that needs the day's shared results is claimed for the read, read with no
 * transaction open, and recorded with the read's answer only while the claim holds.
 */
public interface OutcomeTransactions {

    /** How one application ended. */
    enum Result {
        /** The event left RECEIVED, or was judged to wait. */
        DONE,
        /** The row's compare-and-set was lost; nothing was written. Judge again. */
        LOST,
        /** The event is not RECEIVED, or another application holds it. */
        SKIPPED,
        /** Judged to need the STATE "207" read ({@link Decision.NeedsSharedRead}); nothing was written. */
        NEEDS_READ
    }

    /**
     * Applies the event once.
     *
     * @param key   the event
     * @param judge the rules
     * @return how it ended
     */
    Result applyOnce(KeptEventKey key, BiFunction<KeptEvent, HearingRowState, Decision> judge);

    /**
     * Claims the event for the STATE "207" read, in its own transaction: a new token, the event left
     * RECEIVED ({@code READ_CLAIMED}) and not due until the claim expires, so no other application reads
     * meanwhile.
     *
     * @param key the event
     * @return the claim, or empty when the event is no longer RECEIVED or another live claim holds it
     */
    Optional<SharedReadClaim> claimForRead(KeptEventKey key);

    /**
     * Applies the event once with the read's answer judged in, only while it is RECEIVED with that claim
     * token.
     *
     * @param key   the event
     * @param token the claim token
     * @param judge the rules, the answer judged in
     * @return how it ended: {@link Result#SKIPPED} when the claim no longer holds
     */
    Result recordWithAnswer(KeptEventKey key, UUID token, BiFunction<KeptEvent, HearingRowState, Decision> judge);
}

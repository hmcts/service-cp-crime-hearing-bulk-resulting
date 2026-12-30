package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * What one reconcile run did (006 plan.md, Logging; FR-027), as its {@code job run finished} line and
 * {@code ReconcileObserver.runFinished} carry it. Counts only. The settled counts iterate in status
 * order and cannot be changed.
 *
 * @param settledByStatus    rows settled, by the status written
 * @param resumed            rows resumed at the step where they stopped
 * @param savesResent        rows sent back to READ for their save
 * @param givenUpVerified    give-ups a read showed not shared
 * @param givenUpUnverified  give-ups with no such read
 * @param checksMade         give-up checks read: a check counts its read, so one whose write was lost or
 *                           ended by the fence is counted here and as carried forward
 * @param verified           checks that verified a give-up
 * @param corrected          checks that corrected a give-up to SUCCESS
 * @param expired            unverified give-ups past their verification period
 * @param carriedForward     of the work loaded (slots, checks and rows read from the store), what was not
 *                           reached or acted on before the run ended, and each write lost to another writer: a
 *                           slot whose free was lost or skipped (its lock held), a check, expiry, settlement,
 *                           give-up, resume or save resend whose compare-and-set was lost, and a row left
 *                           undecided
 * @param slotsFreed         orphaned slots whose free took effect; one lost or skipped is counted as carried
 *                           forward, never here
 * @param readsFailed        reads that failed
 * @param readsRefused       reads refused (401 or 403)
 */
public record RunCounts(Map<String, Integer> settledByStatus, int resumed, int savesResent, int givenUpVerified,
                        int givenUpUnverified, int checksMade, int verified, int corrected, int expired,
                        int carriedForward, int slotsFreed, int readsFailed, int readsRefused) {

    /**
     * Copies the map into an unmodifiable one sorted by status, so its order is stable. A null map, status or
     * count is refused with a {@link NullPointerException}.
     *
     * @param settledByStatus    rows settled, by the status written
     * @param resumed            rows resumed
     * @param savesResent        saves resent
     * @param givenUpVerified    verified give-ups
     * @param givenUpUnverified  unverified give-ups
     * @param checksMade         checks read
     * @param verified           checks verified
     * @param corrected          checks corrected
     * @param expired            give-ups expired
     * @param carriedForward     work carried forward
     * @param slotsFreed         slots freed
     * @param readsFailed        reads failed
     * @param readsRefused       reads refused
     */
    public RunCounts {
        settledByStatus.values().forEach(Objects::requireNonNull);
        settledByStatus = Collections.unmodifiableMap(new TreeMap<>(settledByStatus));
    }
}

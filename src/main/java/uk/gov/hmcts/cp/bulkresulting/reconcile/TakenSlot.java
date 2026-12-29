package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Instant;
import java.util.UUID;

/**
 * A taken in-flight slot as read for one run (006 data-model.md, Orphaned slots; FR-023). Whether it is
 * an orphan is judged from the rows and re-checked under the slot's lock by the change that frees it.
 *
 * @param tokenId   the slot number
 * @param hearingId the holder's hearing
 * @param bulkId    the holder's batch
 * @param takenAt   when it was taken
 * @param recorded  whether a PENDING or IN_PROGRESS row records it in {@code inflight_slot}
 */
public record TakenSlot(int tokenId, UUID hearingId, UUID bulkId, Instant takenAt, boolean recorded) {
}

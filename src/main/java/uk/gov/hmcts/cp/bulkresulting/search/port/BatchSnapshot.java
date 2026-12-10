package uk.gov.hmcts.cp.bulkresulting.search.port;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * What the batch store held at one moment, read in one snapshot after the draft reads: it decides
 * what the search returns, labels and counts.
 *
 * @param inFlight        the hearings in flight in any batch
 * @param sharedByBulk    the hearings bulk shared for the searched hearing date
 * @param labelled        the hearings whose latest bulk attempt did not share
 * @param versionsWritten the draft version bulk recorded as its own, by hearing
 * @param inFlightCount   how many hearings the caller has in flight
 */
public record BatchSnapshot(Set<UUID> inFlight, Set<UUID> sharedByBulk, Set<UUID> labelled,
                            Map<UUID, Integer> versionsWritten, int inFlightCount) {

    /**
     * Copies the collections.
     *
     * @param inFlight        the hearings in flight
     * @param sharedByBulk    the hearings shared by bulk
     * @param labelled        the hearings to label
     * @param versionsWritten bulk's draft versions by hearing
     * @param inFlightCount   the caller's in-flight count
     */
    public BatchSnapshot {
        inFlight = Set.copyOf(inFlight);
        sharedByBulk = Set.copyOf(sharedByBulk);
        labelled = Set.copyOf(labelled);
        versionsWritten = Map.copyOf(versionsWritten);
    }
}

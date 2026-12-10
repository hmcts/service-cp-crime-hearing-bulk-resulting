package uk.gov.hmcts.cp.bulkresulting.search.port;

import java.time.LocalDate;
import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/**
 * The search's reads of the service's own batch store: a first read of in flight and shared by bulk,
 * only to skip draft reads for hearings already hidden, then one snapshot that decides the page.
 */
public interface BatchState {

    /**
     * Which of the hearings are in flight in any batch.
     *
     * @param hearingIds the hearings
     * @return those in flight
     */
    Set<UUID> inFlight(Collection<UUID> hearingIds);

    /**
     * Which of the hearings bulk shared, or found shared elsewhere, in a batch for the hearing date,
     * whatever newer rows say.
     *
     * @param hearingIds  the hearings
     * @param hearingDate the searched hearing date
     * @return those shared by bulk
     */
    Set<UUID> sharedByBulk(Collection<UUID> hearingIds, LocalDate hearingDate);

    /**
     * Reads, in one snapshot, what decides the search: the hearings in flight, those bulk shared for
     * the hearing date, those to label, bulk's own draft versions, and the caller's in-flight count.
     *
     * @param hearingIds  the hearings
     * @param hearingDate the searched hearing date
     * @param userId      the caller
     * @return the snapshot
     */
    BatchSnapshot snapshot(Collection<UUID> hearingIds, LocalDate hearingDate, UUID userId);
}

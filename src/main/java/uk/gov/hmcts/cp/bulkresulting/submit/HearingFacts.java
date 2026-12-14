package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * What the submit reads of one hearing in this slice.
 *
 * @param hearingId the hearing
 * @param caseIds   its prosecution case ids, in hearing's order (stored on the row, FR-024)
 * @param personIds its defendant and master defendant ids, used only to decide whether the
 *                  {@code bulkId} may be logged (FR-033a); never stored or logged
 */
public record HearingFacts(UUID hearingId, List<UUID> caseIds, Set<UUID> personIds) {

    /**
     * Copies the collections.
     *
     * @param hearingId the hearing
     * @param caseIds   the case ids
     * @param personIds the defendant and master defendant ids
     */
    public HearingFacts {
        caseIds = List.copyOf(caseIds);
        personIds = Set.copyOf(personIds);
    }
}

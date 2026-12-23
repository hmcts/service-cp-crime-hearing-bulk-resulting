package uk.gov.hmcts.cp.bulkresulting.submit;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * What the submit reads of one hearing.
 *
 * @param hearingId     the hearing
 * @param courtCentreId the court centre hearing records it at (FR-007)
 * @param sittingDates  the dates of its hearing days, each the first ten characters of a
 *                      {@code sittingDay}, in hearing's order (FR-008)
 * @param caseIds       its prosecution case ids, in hearing's order (stored on the row, FR-024)
 * @param personIds     its defendant and master defendant ids, used only to decide whether the
 *                      {@code bulkId} may be logged (FR-033a); never stored or logged
 */
public record HearingFacts(UUID hearingId, UUID courtCentreId, List<LocalDate> sittingDates, List<UUID> caseIds,
                           Set<UUID> personIds) {

    /**
     * Copies the collections.
     *
     * @param hearingId     the hearing
     * @param courtCentreId the court centre
     * @param sittingDates  the sitting dates
     * @param caseIds       the case ids
     * @param personIds     the defendant and master defendant ids
     */
    public HearingFacts {
        sittingDates = List.copyOf(sittingDates);
        caseIds = List.copyOf(caseIds);
        personIds = Set.copyOf(personIds);
    }
}

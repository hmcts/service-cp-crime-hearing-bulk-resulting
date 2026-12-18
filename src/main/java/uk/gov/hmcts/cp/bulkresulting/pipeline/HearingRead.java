package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * What the read step reads of hearing's {@code get.hearing} (consumed-apis.md). Only the ids in
 * {@code targets} are ever stored (FR-019).
 *
 * @param courtCentreId  {@code hearing.courtCentre.id}
 * @param days           {@code hearing.hearingDays}, in hearing's order
 * @param hearingShared  {@code hearing.hasSharedResults}
 * @param hasApplication whether {@code hearing.courtApplications} is non-empty
 * @param targets        the case, defendant, master defendant and offence ids, in hearing's order
 */
public record HearingRead(UUID courtCentreId, List<Day> days, boolean hearingShared, boolean hasApplication,
                          ReadTargets targets) {

    /**
     * Copies the list.
     *
     * @param courtCentreId  the court centre
     * @param days           the days
     * @param hearingShared  the hearing-level flag
     * @param hasApplication whether there is an application
     * @param targets        the ids
     */
    public HearingRead {
        days = List.copyOf(days);
    }

    /**
     * One hearing day.
     *
     * @param day              the first 10 characters of {@code sittingDay}
     * @param hasSharedResults the day's flag
     */
    public record Day(LocalDate day, boolean hasSharedResults) {
    }
}

package uk.gov.hmcts.cp.bulkresulting.search.port;

import java.time.LocalDate;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;

/** The draft result hearing holds for a hearing on a day, read fresh as the calling user. */
public interface HearingDrafts {

    /**
     * The hearing's draft for the day.
     *
     * @param hearingId the hearing
     * @param day       the hearing day searched
     * @param caller    the calling user
     * @return the draft, or {@link HearingDraft.None} when there is none
     * @throws CpDependencyException when no usable answer arrives
     */
    HearingDraft draft(UUID hearingId, LocalDate day, CallerContext caller);
}

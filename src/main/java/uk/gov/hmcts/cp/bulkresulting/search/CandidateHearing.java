package uk.gov.hmcts.cp.bulkresulting.search;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * A hearing day returned by listing's range search, before the share state and the batch store
 * are applied.
 *
 * @param hearingId       the hearing id
 * @param hearingDate     the hearing day
 * @param courtRoomId     the courtroom for that day, if allocated to one
 * @param hearingType     the hearing type description
 * @param hearingDayCount how many days the hearing has, if listing reported it
 * @param cases           the cases, in listing's order
 * @param businessType    the code of the bulk business type whose listing answer returned the
 *                        hearing; null until the search sets it
 */
public record CandidateHearing(UUID hearingId, LocalDate hearingDate, Optional<UUID> courtRoomId,
                               String hearingType, Optional<Long> hearingDayCount, List<ListedCase> cases,
                               String businessType) {

    /**
     * Copies the cases.
     *
     * @param hearingId       the hearing id
     * @param hearingDate     the hearing day
     * @param courtRoomId     the courtroom
     * @param hearingType     the hearing type
     * @param hearingDayCount the number of hearing days
     * @param cases           the cases
     * @param businessType    the business type code, or null
     */
    public CandidateHearing {
        cases = List.copyOf(cases);
    }

    /**
     * A hearing as listing returned it, before the search knows which business type it was found
     * under.
     *
     * @param hearingId       the hearing id
     * @param hearingDate     the hearing day
     * @param courtRoomId     the courtroom
     * @param hearingType     the hearing type
     * @param hearingDayCount the number of hearing days
     * @param cases           the cases
     */
    public CandidateHearing(final UUID hearingId, final LocalDate hearingDate, final Optional<UUID> courtRoomId,
                            final String hearingType, final Optional<Long> hearingDayCount,
                            final List<ListedCase> cases) {
        this(hearingId, hearingDate, courtRoomId, hearingType, hearingDayCount, cases, null);
    }

    /**
     * The same hearing found under a business type.
     *
     * @param code the business type code
     * @return the hearing carrying the code
     */
    public CandidateHearing withBusinessType(final String code) {
        return new CandidateHearing(hearingId, hearingDate, courtRoomId, hearingType, hearingDayCount, cases, code);
    }

    /**
     * Whether the hearing runs over more than one day.
     *
     * @return true for a multi-day hearing
     */
    public boolean isMultiDay() {
        return hearingDayCount.map(count -> count > 1).orElse(false);
    }
}

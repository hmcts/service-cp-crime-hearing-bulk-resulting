package uk.gov.hmcts.cp.bulkresulting.search;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Builds a {@link SearchFilter} from the request and checks the hearing date: today or any earlier
 * date, today being the date in the clock's zone (Europe/London). There is no look-back limit; a
 * future date is refused.
 */
public class SearchFilterFactory {

    private static final int FIRST_PAGE = 1;

    private final Clock clock;

    /**
     * Creates the factory.
     *
     * @param clock the clock, in the zone that decides what today is
     */
    public SearchFilterFactory(final Clock clock) {
        this.clock = clock;
    }

    /**
     * Builds and checks the filter.
     *
     * @param ouCode       the court's OU code
     * @param hearingDate  the hearing date to search
     * @param courtRoomId  the courtroom, or null for all
     * @param session      the session code (AM, PM or AD), or null for any
     * @param businessType the business type code, or null for every bulk business type; the search
     *                     checks that it is one
     * @param page         the page, or null for 1
     * @return the filter
     * @throws HearingDateOutOfRangeException when the hearing date is after today
     * @throws InvalidFilterException          when a value is missing or invalid
     */
    public SearchFilter create(final String ouCode, final LocalDate hearingDate, final UUID courtRoomId,
                               final String session, final String businessType, final Integer page) {
        if (ouCode == null || ouCode.isBlank()) {
            throw new InvalidFilterException("ouCode is required");
        }
        if (hearingDate == null) {
            throw new InvalidFilterException("hearingDate is required");
        }
        if (businessType != null && businessType.isBlank()) {
            throw new InvalidFilterException("businessType must not be empty");
        }
        final int pageNumber = page == null ? FIRST_PAGE : page;
        if (pageNumber < FIRST_PAGE) {
            throw new InvalidFilterException("page must be 1 or more");
        }
        // The message never echoes the date: a date a user typed could be a date of birth.
        if (hearingDate.isAfter(LocalDate.now(clock))) {
            throw new HearingDateOutOfRangeException("hearingDate must be today or an earlier date");
        }
        return new SearchFilter(ouCode.trim().toUpperCase(Locale.ROOT), hearingDate,
                Optional.ofNullable(courtRoomId), Optional.ofNullable(session),
                Optional.ofNullable(businessType), pageNumber);
    }
}

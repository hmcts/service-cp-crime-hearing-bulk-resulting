package uk.gov.hmcts.cp.bulkresulting.search;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BusinessType;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.CourtSession;

/**
 * Builds a {@link SearchFilter} from the request and checks the hearing date against the window:
 * from today to today plus the configured number of days, inclusive. Past dates cannot be searched.
 */
public class SearchFilterFactory {

    private static final int FIRST_PAGE = 1;

    private final Clock clock;
    private final int searchWindowDays;

    /**
     * Creates the factory.
     *
     * @param clock            the clock, in the zone that decides what today is
     * @param searchWindowDays how many days after today a search may reach
     */
    public SearchFilterFactory(final Clock clock, final int searchWindowDays) {
        this.clock = clock;
        this.searchWindowDays = searchWindowDays;
    }

    /**
     * Builds and checks the filter.
     *
     * @param ouCode       the court's OU code
     * @param hearingDate  the hearing date to search
     * @param courtRoomId  the courtroom, or null for all
     * @param session      the session, or null for any
     * @param businessType the business type, or null for both
     * @param page         the page, or null for 1
     * @return the filter
     * @throws HearingDateOutOfRangeException when the hearing date is outside the window
     * @throws InvalidFilterException          when a value is missing or invalid
     */
    public SearchFilter create(final String ouCode, final LocalDate hearingDate, final UUID courtRoomId,
                               final CourtSession session, final BusinessType businessType, final Integer page) {
        if (ouCode == null || ouCode.isBlank()) {
            throw new InvalidFilterException("ouCode is required");
        }
        if (hearingDate == null) {
            throw new InvalidFilterException("hearingDate is required");
        }
        final LocalDate today = LocalDate.now(clock);
        if (hearingDate.isBefore(today)) {
            throw new HearingDateOutOfRangeException("hearingDate must not be in the past");
        }
        if (hearingDate.isAfter(today.plusDays(searchWindowDays))) {
            throw new HearingDateOutOfRangeException("hearingDate must not be more than " + searchWindowDays
                    + " days after today");
        }
        final int pageNumber = page == null ? FIRST_PAGE : page;
        if (pageNumber < FIRST_PAGE) {
            throw new InvalidFilterException("page must be 1 or more");
        }
        return new SearchFilter(ouCode.trim().toUpperCase(Locale.ROOT), hearingDate,
                Optional.ofNullable(courtRoomId), session == null ? CourtSession.ANY : session,
                Optional.ofNullable(businessType), pageNumber);
    }
}

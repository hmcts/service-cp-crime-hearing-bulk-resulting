package uk.gov.hmcts.cp.bulkresulting.search;

import java.time.LocalDate;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Builds a {@link SearchFilter} from the request. Any hearing date, past or future, is accepted:
 * there is no date-range restriction; only a missing date is refused here (a malformed one never
 * binds).
 */
public class SearchFilterFactory {

    private static final int FIRST_PAGE = 1;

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
     * @throws InvalidFilterException when a value is missing or invalid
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
        return new SearchFilter(ouCode.trim().toUpperCase(Locale.ROOT), hearingDate,
                Optional.ofNullable(courtRoomId), Optional.ofNullable(session),
                Optional.ofNullable(businessType), pageNumber);
    }
}

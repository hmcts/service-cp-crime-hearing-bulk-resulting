package uk.gov.hmcts.cp.bulkresulting.search;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/**
 * A search as the caller asked for it, with defaults applied.
 *
 * @param ouCode       the court's OU code, upper case
 * @param hearingDate  the hearing date searched
 * @param courtRoomId  the courtroom, or empty for all
 * @param session      the session code, AM, PM or AD, or empty for any session
 * @param businessType the business type code, or empty for every bulk business type
 * @param page         the page, from 1
 */
public record SearchFilter(String ouCode, LocalDate hearingDate, Optional<UUID> courtRoomId,
                           Optional<String> session, Optional<String> businessType, int page) {

    /**
     * The same filter without the page, which keys the candidate cache.
     *
     * @return the filter on page 1
     */
    public SearchFilter withoutPage() {
        return new SearchFilter(ouCode, hearingDate, courtRoomId, session, businessType, 1);
    }
}

package uk.gov.hmcts.cp.bulkresulting.submit.port;

import java.time.LocalDate;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.ListedHearings;

/**
 * The allocated magistrates' hearings listing lists at a court on a date in sessions of one
 * business type, read fresh from listing's range search as the submitter (003 consumed read 5).
 */
public interface BulkListings {

    /**
     * Lists the hearings of one business type.
     *
     * @param ouCode       the court's OU code
     * @param date         the batch's hearing date
     * @param businessType the business type
     * @param caller       the submitter
     * @return every hearing id listing returned, and whether its answer was truncated
     * @throws CpDependencyException when no usable answer arrives
     */
    ListedHearings listed(String ouCode, LocalDate date, String businessType, CallerContext caller);
}

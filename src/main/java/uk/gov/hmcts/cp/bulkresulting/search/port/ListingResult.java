package uk.gov.hmcts.cp.bulkresulting.search.port;

import java.util.List;
import java.util.Optional;
import uk.gov.hmcts.cp.bulkresulting.search.CandidateHearing;

/**
 * Listing's answer to one range search.
 *
 * @param results   the number of matches listing reports, which may exceed what it returned
 * @param pageCount the number of pages listing reports, when it reports one
 * @param hearings  the hearing days it returned
 */
public record ListingResult(long results, Optional<Integer> pageCount, List<CandidateHearing> hearings) {

    /**
     * Copies the hearings.
     *
     * @param results   the number of matches
     * @param pageCount the number of pages
     * @param hearings  the hearing days
     */
    public ListingResult {
        hearings = List.copyOf(hearings);
    }

    /**
     * An answer with no page count.
     *
     * @param results  the number of matches
     * @param hearings the hearing days
     */
    public ListingResult(final long results, final List<CandidateHearing> hearings) {
        this(results, Optional.empty(), hearings);
    }
}

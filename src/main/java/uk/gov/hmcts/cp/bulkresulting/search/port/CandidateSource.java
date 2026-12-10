package uk.gov.hmcts.cp.bulkresulting.search.port;

/** The candidate hearings from a range search, read as the calling user. */
public interface CandidateSource {

    /**
     * Runs one range search.
     *
     * @param query  the search
     * @param caller the calling user
     * @return the reported number of matches and the hearing days returned
     */
    ListingResult rangeSearch(ListingQuery query, CallerContext caller);
}

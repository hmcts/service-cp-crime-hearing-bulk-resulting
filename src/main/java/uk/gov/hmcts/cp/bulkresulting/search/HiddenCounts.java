package uk.gov.hmcts.cp.bulkresulting.search;

/**
 * How many listed, eligible hearings the search hid, each counted under the first reason that hid
 * it. Carried on the page for the log line, never in the response.
 *
 * @param inFlight     hidden as in flight in a batch
 * @param sharedByBulk hidden as shared by bulk for the searched hearing date
 * @param draft        hidden by a draft
 */
public record HiddenCounts(int inFlight, int sharedByBulk, int draft) {

    /** Nothing hidden. */
    public static final HiddenCounts NONE = new HiddenCounts(0, 0, 0);
}

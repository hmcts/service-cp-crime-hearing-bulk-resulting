package uk.gov.hmcts.cp.bulkresulting.search.port;

import java.util.Optional;

/** The court centre and its courtrooms for an OU code, read as the calling user. */
public interface Courts {

    /** The dependency's short name, used in errors and logs whichever adapter reads it. */
    String DEPENDENCY = "referencedata";

    /**
     * The court centre with an OU code.
     *
     * @param ouCode the OU code
     * @param caller the calling user
     * @return the court, or empty when there is no such court centre
     */
    Optional<Court> court(String ouCode, CallerContext caller);
}

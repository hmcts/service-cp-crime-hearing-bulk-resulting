package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;

/**
 * The access re-check before a row's first command (FR-018, FR-018a): may the submitter still use bulk
 * resulting, by the rule in force for {@code POST /batches}? A permission read that fails is classified
 * by FR-034's query column, like any other query, and decides the result before the rule's answer.
 */
public interface AccessRecheck {

    /** What the rule answered, once the submitter's permissions were read. */
    enum Verdict {
        /** The submitter may still submit a batch. */
        PASSED,
        /** The permission is gone (FR-018b). */
        WITHDRAWN
    }

    /**
     * Re-checks the submitter, reading their permissions as them.
     *
     * @param submitterId the submitter
     * @return the verdict, or the permission read's failure
     */
    QueryResult<Verdict> recheck(UUID submitterId);
}

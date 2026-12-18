package uk.gov.hmcts.cp.bulkresulting.security;

import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;

/** The submitter's permissions, read as the submitter: one request, no retry, classified by FR-034. */
public interface SubmitterPermissions {

    /**
     * Reads usersgroups' logged-in-user permissions as the submitter.
     *
     * @param submitterId the submitter
     * @return the permissions, or the read's failure
     */
    QueryResult<UserPermissions> permissions(UUID submitterId);
}

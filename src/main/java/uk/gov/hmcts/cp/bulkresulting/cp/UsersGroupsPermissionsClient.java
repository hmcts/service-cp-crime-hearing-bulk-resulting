package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.Duration;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.security.SubmitterPermissions;
import uk.gov.hmcts.cp.bulkresulting.security.UserPermissions;

/** usersgroups' logged-in-user permissions, as the submitter. Not built yet. */
public class UsersGroupsPermissionsClient implements SubmitterPermissions {

    /**
     * Creates the client.
     *
     * @param baseUrl        {@code CP_BASE_URL}
     * @param connectTimeout the connect timeout
     * @param readTimeout    the read timeout
     */
    public UsersGroupsPermissionsClient(final String baseUrl, final Duration connectTimeout,
                                        final Duration readTimeout) {
        // Seam: nothing is called yet.
    }

    @Override
    public QueryResult<UserPermissions> permissions(final UUID submitterId) {
        return new QueryResult.Unavailable<>("failure=not-built");
    }
}

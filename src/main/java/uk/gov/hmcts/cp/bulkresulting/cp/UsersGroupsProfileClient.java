package uk.gov.hmcts.cp.bulkresulting.cp;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitterProfile;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitterProfileException;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitterProfiles;

/**
 * Reads the submitter's own profile from usersgroups' {@code get-logged-in-user-details}, as the
 * submitter (003 FR-006). No answer is {@code AUTHORISATION_UNAVAILABLE}; a refusal (401 or 403), a
 * 404, any other error, an unreadable body, a missing or blank field or a {@code userId} other than the
 * caller's is {@code DEPENDENCY_FAILED},
 * never 401 or 403.
 */
public class UsersGroupsProfileClient implements SubmitterProfiles {

    /** Short name used in logs and errors. */
    public static final String DEPENDENCY = "usersgroups";
    private static final String PATH = "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user";
    private static final String ACCEPT = "application/vnd.usersgroups.logged-in-user-details+json";

    private final CpHttpClient http;

    /**
     * Creates the client.
     *
     * @param http the Common Platform HTTP client
     */
    public UsersGroupsProfileClient(final CpHttpClient http) {
        this.http = http;
    }

    @Override
    public SubmitterProfile profile(final CallerContext caller) {
        final Optional<JsonNode> body;
        try {
            body = http.getJson(DEPENDENCY, http.uri(PATH, Map.of()), ACCEPT, caller);
        } catch (final CpDependencyException failure) {
            throw new SubmitterProfileException(failure.getKind() == CpDependencyException.Kind.UNAVAILABLE,
                    failure.getUpstreamStatus(), "usersgroups did not give the submitter's profile");
        }
        final Optional<UUID> userId = body.flatMap(node -> JsonFields.uuid(node, "userId"));
        final Optional<String> firstName = body.flatMap(node -> JsonFields.text(node, "firstName"));
        final Optional<String> lastName = body.flatMap(node -> JsonFields.text(node, "lastName"));
        if (userId.isEmpty() || firstName.isEmpty() || lastName.isEmpty()
                || !userId.get().toString().equalsIgnoreCase(caller.userId())) {
            throw new SubmitterProfileException(false, 200, "usersgroups gave an incomplete profile");
        }
        return new SubmitterProfile(userId.get(), firstName.get(), lastName.get());
    }
}

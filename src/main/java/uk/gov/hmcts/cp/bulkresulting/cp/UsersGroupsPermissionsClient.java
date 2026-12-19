package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.security.SubmitterPermissions;
import uk.gov.hmcts.cp.bulkresulting.security.UserPermissions;

/**
 * usersgroups' logged-in-user permissions for the pipeline's access re-check, as the submitter (004
 * contracts/consumed-apis.md, usersgroups; FR-018a). Made through {@link PipelineQueryHttp}: no
 * correlation id, one request with the pipeline's timeouts and no retry, the result classified by
 * FR-034's query column. Reads the group names and each permission's {@code object} and
 * {@code action} only; an answer with no {@code permissions} array, or with a group or permission
 * that is not an object or a name or field that is not text, is unreadable.
 */
public class UsersGroupsPermissionsClient implements SubmitterPermissions {

    /** Short name used in logs and failure details. */
    public static final String DEPENDENCY = "usersgroups";
    private static final String PATH = "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String ACCEPT = "application/vnd.usersgroups.get-logged-in-user-permissions+json";
    private static final String PERMISSIONS_FIELD = "permissions";

    private final PipelineQueryHttp http;

    /**
     * Creates the client.
     *
     * @param baseUrl        {@code CP_BASE_URL}
     * @param connectTimeout the connect timeout
     * @param readTimeout    the read timeout
     */
    public UsersGroupsPermissionsClient(final String baseUrl, final Duration connectTimeout,
                                        final Duration readTimeout) {
        this(baseUrl, connectTimeout, readTimeout, new NoOpCallObserver());
    }

    /**
     * Creates the client, telling the call hook of each attempt.
     *
     * @param baseUrl        {@code CP_BASE_URL}
     * @param connectTimeout the connect timeout
     * @param readTimeout    the read timeout
     * @param observer       the call hook
     */
    public UsersGroupsPermissionsClient(final String baseUrl, final Duration connectTimeout,
                                        final Duration readTimeout, final CallObserver observer) {
        this.http = new PipelineQueryHttp(baseUrl, connectTimeout, readTimeout, DEPENDENCY, "read", observer);
    }

    @Override
    public QueryResult<UserPermissions> permissions(final UUID submitterId) {
        return http.get("usersgroups.get-logged-in-user-permissions", http.uri(PATH), ACCEPT, submitterId,
                UsersGroupsPermissionsClient::read);
    }

    private static UserPermissions read(final JsonNode body) {
        if (!body.isObject() || !body.path(PERMISSIONS_FIELD).isArray()) {
            throw new UnreadableAnswerException();
        }
        final List<String> groups = new ArrayList<>();
        for (final JsonNode group : objects(body, "groups")) {
            groups.add(text(group, "groupName"));
        }
        final List<UserPermissions.Permission> permissions = new ArrayList<>();
        for (final JsonNode permission : objects(body, PERMISSIONS_FIELD)) {
            permissions.add(new UserPermissions.Permission(text(permission, "object"), text(permission, "action")));
        }
        return new UserPermissions(groups.stream().filter(Objects::nonNull).toList(), permissions);
    }

    /** A field absent or null is empty; present, it must be an array of objects. */
    private static List<JsonNode> objects(final JsonNode node, final String field) {
        final JsonNode value = node.get(field);
        if (value != null && !value.isNull() && !value.isArray()) {
            throw new UnreadableAnswerException();
        }
        final List<JsonNode> items = JsonFields.array(node, field);
        if (items.stream().anyMatch(item -> !item.isObject())) {
            throw new UnreadableAnswerException();
        }
        return items;
    }

    /** Absent or null is no value; present, it must be text. */
    private static String text(final JsonNode node, final String field) {
        final JsonNode value = node.get(field);
        final String text;
        if (value == null || value.isNull()) {
            text = null;
        } else if (value.isString()) {
            text = value.asString();
        } else {
            throw new UnreadableAnswerException();
        }
        return text;
    }
}

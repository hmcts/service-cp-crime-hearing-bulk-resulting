package uk.gov.hmcts.cp.bulkresulting.filters;

import tools.jackson.databind.node.JsonNodeFactory;

/**
 * The usersgroups permissions the authorisation rules in {@code acl/bulkresulting-rules.drl} check, each
 * as the {@code {"object":...,"action":...}} JSON that {@code UserAndGroupProvider.hasPermission} reads.
 * usersgroups compares object and action ignoring case.
 */
public final class PermissionRuleConstants {

    private static final String OBJECT = "object";
    private static final String ACTION = "action";

    private PermissionRuleConstants() {
    }

    /**
     * The "Bulk resulting for Enforcement" permission (CRA-394), held through the "Bulk resulting" role.
     *
     * @return the permission as {@code {"object":"Bulk resulting for Enforcement","action":"Home page link"}}
     */
    public static String bulkResultingForEnforcementAccessPermission() {
        return JsonNodeFactory.instance.objectNode()
                .put(OBJECT, "Bulk resulting for Enforcement")
                .put(ACTION, "Home page link")
                .toString();
    }
}

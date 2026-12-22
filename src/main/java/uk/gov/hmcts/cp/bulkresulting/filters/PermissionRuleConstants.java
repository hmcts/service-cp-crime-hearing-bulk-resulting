package uk.gov.hmcts.cp.bulkresulting.filters;

import tools.jackson.databind.node.JsonNodeFactory;

/**
 * The usersgroups permissions the authorisation rules in {@code acl/bulkresulting-rules.drl} check, each
 * as the {@code {"object":...,"action":...}} JSON that {@code UserAndGroupProvider.hasPermission} reads.
 * usersgroups compares object and action ignoring case. Also the usersgroups group the support rule
 * admits, as {@code UserAndGroupProvider.isMemberOfAnyOfTheSuppliedGroups} reads a group's name.
 */
public final class PermissionRuleConstants {

    private static final String OBJECT = "object";
    private static final String ACTION = "action";

    private PermissionRuleConstants() {
    }

    /**
     * The existing usersgroups group "Second Line Support", admitted to the two batch reads only
     * (003 FR-036, User Story 7 scenario 2).
     *
     * @return the group's name
     */
    public static String secondLineSupportGroup() {
        return "Second Line Support";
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

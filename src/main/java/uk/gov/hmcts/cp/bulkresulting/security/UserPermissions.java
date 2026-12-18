package uk.gov.hmcts.cp.bulkresulting.security;

import java.util.List;

/**
 * What usersgroups' logged-in-user permissions give the re-check: the group names and the permissions
 * ({@code object}, {@code action}). Read as the submitter; nothing else is kept.
 *
 * @param groups      the group names
 * @param permissions the permissions
 */
public record UserPermissions(List<String> groups, List<Permission> permissions) {

    /**
     * Copies the lists.
     *
     * @param groups      the group names
     * @param permissions the permissions
     */
    public UserPermissions {
        groups = List.copyOf(groups);
        permissions = List.copyOf(permissions);
    }

    /**
     * One permission.
     *
     * @param object the object, or null
     * @param action the action, or null
     */
    public record Permission(String object, String action) {
    }
}

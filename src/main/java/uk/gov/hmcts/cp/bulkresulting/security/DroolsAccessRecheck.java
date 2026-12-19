package uk.gov.hmcts.cp.bulkresulting.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.AccessRecheck;
import uk.gov.moj.cpp.authz.drools.Action;
import uk.gov.moj.cpp.authz.drools.DroolsAuthzEngine;
import uk.gov.moj.cpp.authz.http.AuthzPrincipal;
import uk.gov.moj.cpp.authz.http.dto.UserPermission;
import uk.gov.moj.cpp.authz.http.providers.RequestUserAndGroupProvider;
import uk.gov.moj.cpp.authz.http.providers.UserAndGroupProvider;

/**
 * The access re-check (004 FR-018, FR-018a; plan.md, Re-check): evaluates the service's own Drools
 * rules for {@code bulkresulting.submit-batch}, the action of {@code POST /batches}, with a lazy
 * provider for the submitter. The submit's rule is the permission rule, so the provider reads
 * usersgroups' permissions as the submitter, once, when the rule first asks, and answers as the
 * authorisation filter's own provider does (permissions and group names compared ignoring case).
 *
 * <p>A permission read that fails is recorded by the provider, which answers no to the rule, and the
 * recorded failure decides the result before the rule's answer: refused, unavailable, rejected or
 * unreadable, as FR-034's query column classifies it. Otherwise the rule's answer is the verdict:
 * PASSED, or WITHDRAWN when the permission is gone. Nothing is logged here.</p>
 */
public class DroolsAccessRecheck implements AccessRecheck {

    /** The action the re-check evaluates: {@code POST /batches} (003 FR-036a). */
    public static final String SUBMIT_BATCH = "bulkresulting.submit-batch";
    private static final ObjectMapper PERMISSION_READER = new ObjectMapper();

    private final DroolsAuthzEngine engine;
    private final SubmitterPermissions permissions;

    /**
     * Creates the re-check.
     *
     * @param engine      the rules engine, over the service's {@code acl/*.drl}
     * @param permissions the submitter's permissions
     */
    public DroolsAccessRecheck(final DroolsAuthzEngine engine, final SubmitterPermissions permissions) {
        this.engine = engine;
        this.permissions = permissions;
    }

    @Override
    public QueryResult<Verdict> recheck(final UUID submitterId) {
        final LazySubmitter submitter = new LazySubmitter(submitterId);
        final boolean allowed = engine.evaluate(submitter, new Action(SUBMIT_BATCH, Map.of()));
        return submitter.failure().orElseGet(() -> new QueryResult.Ok<>(allowed ? Verdict.PASSED : Verdict.WITHDRAWN));
    }

    /** A failed read, carried as the re-check's own result (FR-034, query column). */
    // Every variant is named so a new one fails to compile; Unreadable carries nothing to use.
    @SuppressWarnings("PMD.UnusedLocalVariable")
    private static QueryResult<Verdict> asVerdict(final QueryResult<UserPermissions> failed) {
        return switch (failed) {
            case QueryResult.Refused<UserPermissions> refused -> new QueryResult.Refused<>(refused.status());
            case QueryResult.Unavailable<UserPermissions> unavailable -> new QueryResult.Unavailable<>(unavailable.detail());
            case QueryResult.Rejected<UserPermissions> rejected -> new QueryResult.Rejected<>(rejected.status());
            case QueryResult.Unreadable<UserPermissions> unreadable -> new QueryResult.Unreadable<>();
            case QueryResult.Ok<UserPermissions> ok -> throw new IllegalArgumentException("A usable answer is no failure");
        };
    }

    /** The submitter as the rules see them, read from usersgroups on the rule's first question. */
    private final class LazySubmitter implements UserAndGroupProvider {

        private final UUID submitterId;
        private UserAndGroupProvider read;
        private QueryResult<Verdict> readFailure;

        private LazySubmitter(final UUID submitterId) {
            this.submitterId = submitterId;
        }

        @Override
        public boolean isMemberOfAnyOfTheSuppliedGroups(final Action action, final String... groups) {
            return provider().map(provider -> provider.isMemberOfAnyOfTheSuppliedGroups(action, groups))
                    .orElse(false);
        }

        @Override
        public boolean hasPermission(final Action action, final String... wanted) {
            return provider().map(provider -> provider.hasPermission(action, wanted)).orElse(false);
        }

        private Optional<QueryResult<Verdict>> failure() {
            return Optional.ofNullable(readFailure);
        }

        /** The filter's own provider over the submitter's permissions, or empty once the read has failed. */
        private Optional<UserAndGroupProvider> provider() {
            if (read == null && readFailure == null) {
                final QueryResult<UserPermissions> answer = permissions.permissions(submitterId);
                if (answer instanceof QueryResult.Ok<UserPermissions> ok) {
                    read = principal(ok.value());
                } else {
                    readFailure = asVerdict(answer);
                }
            }
            return Optional.ofNullable(read);
        }

        private UserAndGroupProvider principal(final UserPermissions held) {
            return new RequestUserAndGroupProvider(new AuthzPrincipal(submitterId.toString(), null, null, null,
                    new LinkedHashSet<>(held.groups()), held.permissions().stream()
                    .map(permission -> new UserPermission(null, permission.object(), permission.action(), null))
                    .toList()), PERMISSION_READER);
        }
    }
}

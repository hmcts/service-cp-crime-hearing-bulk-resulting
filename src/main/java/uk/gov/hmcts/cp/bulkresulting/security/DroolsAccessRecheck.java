package uk.gov.hmcts.cp.bulkresulting.security;

import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.AccessRecheck;
import uk.gov.moj.cpp.authz.drools.DroolsAuthzEngine;

/** The access re-check over the service's own Drools rules. Not built yet. */
public class DroolsAccessRecheck implements AccessRecheck {

    private final DroolsAuthzEngine engine;
    private final SubmitterPermissions permissions;

    /**
     * Creates the re-check.
     *
     * @param engine      the rules engine
     * @param permissions the submitter's permissions
     */
    public DroolsAccessRecheck(final DroolsAuthzEngine engine, final SubmitterPermissions permissions) {
        this.engine = engine;
        this.permissions = permissions;
    }

    @Override
    public QueryResult<Verdict> recheck(final UUID submitterId) {
        return new QueryResult.Unavailable<>("failure=not-built");
    }
}

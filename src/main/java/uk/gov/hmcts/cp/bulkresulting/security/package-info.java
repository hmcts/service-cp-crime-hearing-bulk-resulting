/**
 * The pipeline's access re-check (004 FR-018, FR-018a): {@code DroolsAccessRecheck} implements
 * {@code pipeline.port.AccessRecheck} by evaluating the service's own Drools rules
 * ({@code acl/*.drl}) for {@code bulkresulting.submit-batch}, with the submitter's permissions read
 * lazily through {@code SubmitterPermissions} (usersgroups, as the submitter).
 *
 * <p>May depend on {@code pipeline} (its port and {@code QueryResult}) and the authorisation filter's
 * Drools engine; the core never depends on this package.</p>
 */
package uk.gov.hmcts.cp.bulkresulting.security;

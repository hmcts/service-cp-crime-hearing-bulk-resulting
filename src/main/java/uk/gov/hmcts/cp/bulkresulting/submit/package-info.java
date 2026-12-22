/**
 * The batch submit's application core (003-batch-submit): checks a submission, answers a replay and
 * takes the hearings, against the ports in {@code submit.port} only.
 *
 * <p>This slice builds FR-001 (the request) and FR-024 (what the batch records), with the request
 * checks, the replay rule and the submitter profile read those two need, and the court consistency
 * checks of FR-007 to FR-011 (court centre, hearings, bulk business type). The template checks of
 * FR-012 to FR-018 are not built yet, so the UI stub answers, storing nothing, unless
 * {@code bulkresulting.submit.enabled} is true (constitution Principle VI: no hearing may be taken
 * in a deployed environment before those checks exist).
 *
 * <p>May depend on {@code search.port} (the caller context, the dependency failure, and 002's
 * {@code BulkBusinessTypes} for FR-010), on {@code search}'s {@code BoundedParallel} and
 * {@code TooManyResultsException}, and on {@code template}; never on HTTP, JDBC, Spring Web or
 * generated contract types.
 */
package uk.gov.hmcts.cp.bulkresulting.submit;

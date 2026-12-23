/**
 * Adapters for the Common Platform context APIs (reference data, listing, hearing and progression),
 * each called as the user with the caller's {@code CJSCPPUID}. The bulk business types are the rota
 * business types reference data flags {@code bulkResulting}, held for 5 minutes.
 *
 * <p>The clients implement the ports in {@code search.port}, {@code submit.port} and
 * {@code pipeline.port} and may depend on those packages and their records; the pipeline's clients
 * ({@code HearingCommandClient}, {@code HearingReadClient}, {@code NotepadDefinitionsClient}, reference
 * data's notepad definitions for the save, held per batch on each instance, and {@code UsersGroupsPermissionsClient}, which implements
 * {@code security.SubmitterPermissions} for the access re-check) act as the batch's submitter; the
 * query clients share {@code PipelineQueryHttp}, and the commands go through
 * {@code GuardedCommandClient}, whose write guard sends no body byte once the command's send window has
 * passed; the save's body is {@code DraftBody}'s and the share's {@code ShareBody}'s. The pipeline's clients tell the call hook ({@code pipeline.port.CallObserver}) of every
 * attempt, and default it to {@code pipeline.defaults}' no-op where it is not given. 006's {@code ReconcileHearingReader} implements {@code reconcile.HearingRecordReader} over its
 * own {@code HearingReadClient} (reconcile's timeouts), as the batch's submitter; it is not a
 * {@code HearingQueries} bean. The core never depends on this package.
 */
package uk.gov.hmcts.cp.bulkresulting.cp;

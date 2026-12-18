/**
 * The adapter over the service's own batch tables ({@code bulk_resulting},
 * {@code bulk_resulting_hearing}, {@code bulk_inflight}) and the draft-ownership record
 * ({@code bulk_draft_owner}).
 *
 * <p>{@code JdbcHearingRows}, {@code JdbcDraftOwners} and {@code JdbcBatches} implement the
 * pipeline's row, draft-ownership and batch ports ({@code pipeline.port}). {@code BatchStateRepository} implements
 * {@code search.port.BatchState} and {@code NoBulkDraftVersions} implements
 * {@code search.port.BulkDraftVersions}; this package may depend on those ports and their records,
 * and the core never depends on it. {@code JdbcHearingRows} and {@code BatchRollup} tell 007's hook
 * ({@code PipelineObserver}) of each claim, each final move (the template pass's and the permission
 * sweep's included) and each roll-up that changes the batch, inside the transaction that made it.
 */
package uk.gov.hmcts.cp.bulkresulting.batch;

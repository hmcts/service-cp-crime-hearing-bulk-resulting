/**
 * The adapter over the service's own batch tables ({@code bulk_resulting},
 * {@code bulk_resulting_hearing}, {@code bulk_inflight}) and the draft-ownership record
 * ({@code bulk_draft_owner}).
 *
 * <p>{@code JdbcHearingRows} and {@code JdbcDraftOwners} implement the pipeline's row and
 * draft-ownership ports ({@code pipeline.port}). {@code BatchStateRepository} implements
 * {@code search.port.BatchState} and {@code NoBulkDraftVersions} implements
 * {@code search.port.BulkDraftVersions}; this package may depend on those ports and their records,
 * and the core never depends on it.
 */
package uk.gov.hmcts.cp.bulkresulting.batch;

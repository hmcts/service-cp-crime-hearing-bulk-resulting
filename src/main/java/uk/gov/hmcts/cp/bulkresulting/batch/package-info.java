/**
 * The adapter over the service's own batch tables ({@code bulk_resulting},
 * {@code bulk_resulting_hearing}, {@code bulk_inflight}), read only until the submit feature.
 *
 * <p>{@code BatchStateRepository} implements {@code search.port.BatchState} and
 * {@code NoBulkDraftVersions} implements {@code search.port.BulkDraftVersions}; this package may
 * depend on {@code search.port}, and the core never depends on it.
 */
package uk.gov.hmcts.cp.bulkresulting.batch;

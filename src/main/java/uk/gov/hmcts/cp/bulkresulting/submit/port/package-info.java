/**
 * The batch submit's ports: the submitter's profile, the court centres, the hearings, the listings, the
 * batch store and its support reads (002's {@code search.port.BulkBusinessTypes} is reused). Adapters in
 * {@code cp} and {@code batch} implement them; the core never depends on an adapter.
 */
package uk.gov.hmcts.cp.bulkresulting.submit.port;

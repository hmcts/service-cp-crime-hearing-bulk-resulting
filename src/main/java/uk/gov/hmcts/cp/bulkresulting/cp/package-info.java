/**
 * Adapters for the Common Platform context APIs (reference data, listing, hearing and progression),
 * each called as the user with the caller's {@code CJSCPPUID}. The bulk business types are the rota
 * business types reference data flags {@code bulkResulting}, held for 5 minutes.
 *
 * <p>The clients implement the ports in {@code search.port} and may depend on {@code search} and
 * {@code search.port}; the core never depends on this package.
 */
package uk.gov.hmcts.cp.bulkresulting.cp;

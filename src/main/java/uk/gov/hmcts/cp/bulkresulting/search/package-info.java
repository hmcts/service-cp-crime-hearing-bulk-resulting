/**
 * The hearing search use case: the filter rules, the search itself, row order and paging.
 *
 * <p>The core reads only through the ports in {@code search.port}. It imports no HTTP, JSON, JDBC,
 * Spring Web or generated contract type, and nothing from {@code cp}, {@code batch} or {@code web}.
 */
package uk.gov.hmcts.cp.bulkresulting.search;

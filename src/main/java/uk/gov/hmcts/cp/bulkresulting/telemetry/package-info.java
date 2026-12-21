/**
 * The default adapters of 003-batch-submit's observer ports: the template check recorder and the
 * submit observer, each wired only where no other bean is given, so a later feature may replace
 * them. May depend on {@code submit.port} and {@code template.port} only; the core never depends on
 * this package.
 */
package uk.gov.hmcts.cp.bulkresulting.telemetry;

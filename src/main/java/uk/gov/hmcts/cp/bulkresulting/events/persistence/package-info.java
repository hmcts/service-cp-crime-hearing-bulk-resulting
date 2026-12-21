/**
 * JDBC adapters for the outcome events: the intake lookup, the kept-event store and the applying
 * transactions, which also write the draft-ownership record ({@code bulk_draft_owner}) on a confirmed
 * save; 005 is that table's only writer. {@code OutcomeLogLine} writes each line about a kept event
 * once its transaction commits, its identifiers and codes in the MDC as 007's telemetry contract names
 * them (FR-010, FR-025).
 */
package uk.gov.hmcts.cp.bulkresulting.events.persistence;

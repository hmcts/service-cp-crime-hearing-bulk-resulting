/**
 * JDBC adapters for the outcome events: the intake lookup, the kept-event store and the applying
 * transactions, which also write the draft-ownership record ({@code bulk_draft_owner}) on a confirmed
 * save; 005 is that table's only writer.
 */
package uk.gov.hmcts.cp.bulkresulting.events.persistence;

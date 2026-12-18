/**
 * The pipeline's ports: the row store (with the template pass's list, stored template and move), hearing's commands and queries, the access re-check, the
 * draft-ownership record,
 * the dispatch gate, the outcome source and
 * the expired-wait pair 006 replaces (row-contract.md). Adapters implement them in {@code batch},
 * {@code cp}, {@code security}, {@code scheduling} and {@code events}.
 */
package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

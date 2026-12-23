/**
 * The pipeline's ports: the row store (with the template pass's list, stored template and move), the
 * share's read of its batch ({@code Batches}), hearing's commands and queries, the access re-check, the
 * draft-ownership record, the in-flight slots made sure of at start-up ({@code InflightSlots}),
 * the dispatch gate, the outcome source and
 * the expired-wait pair 006 replaces (row-contract.md), and the hook ports 007 binds (plan.md, Seams
 * with 007): {@code PollGate}, {@code PipelineObserver} and {@code CallObserver}, with their records.
 * No port here imports a 007 type. Adapters implement them in {@code batch},
 * {@code cp}, {@code security}, {@code scheduling} and {@code events}.
 */
package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

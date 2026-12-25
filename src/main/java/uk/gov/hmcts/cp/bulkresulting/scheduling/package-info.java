/**
 * Scheduling adapters: the pipeline's poller, its default poll gate ({@code ReadinessPollGate}, open
 * while the application accepts traffic and checked before the dispatch gate) and its dispatch gate
 * (004); reconcile's lease over {@code bulk_job_lock} ({@code JdbcRunLock}, implementing
 * {@code reconcile.RunLock} on the database clock) and its firing ({@code ReconcileScheduler}, on its own
 * one-thread task scheduler and 004's poll gate, never the dispatch gate) (006). They call the cores through their ports and hold no rule of
 * their own.
 */
package uk.gov.hmcts.cp.bulkresulting.scheduling;

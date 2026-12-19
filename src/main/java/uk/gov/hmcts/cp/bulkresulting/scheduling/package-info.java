/**
 * Scheduling adapters: the pipeline's poller, its default poll gate ({@code ReadinessPollGate}, open
 * while the application accepts traffic and checked before the dispatch gate) and its dispatch gate
 * (004). They call the pipeline
 * core through its ports and hold no rule of their own.
 */
package uk.gov.hmcts.cp.bulkresulting.scheduling;

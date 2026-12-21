/**
 * The outcome events' ports: the intake lookup, the kept-event store, the applying transactions, and
 * the outcome events observer (the telemetry hook) with its no-op default,
 * {@code NoOpOutcomeEventObserver}, which 007 replaces through {@code @ConditionalOnMissingBean} in
 * {@code OutcomeEventsDefaultsAutoConfiguration}.
 */
package uk.gov.hmcts.cp.bulkresulting.events.port;

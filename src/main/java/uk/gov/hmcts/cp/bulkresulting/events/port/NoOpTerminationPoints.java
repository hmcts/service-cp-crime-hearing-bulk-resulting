package uk.gov.hmcts.cp.bulkresulting.events.port;

/**
 * Production's termination points: does nothing at any point. Only the resilience suite replaces it
 * ({@code @ConditionalOnMissingBean}).
 */
public class NoOpTerminationPoints implements TerminationPoints {
}

package uk.gov.hmcts.cp.bulkresulting.events.port;

/**
 * 005's default outcome events observer: records nothing, until 007 supplies its own bean, which
 * replaces this one ({@code @ConditionalOnMissingBean}).
 */
public class NoOpOutcomeEventObserver implements OutcomeEventObserver {
}

package uk.gov.hmcts.cp.bulkresulting.config;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpOutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpTerminationPoints;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.TerminationPoints;

/**
 * 005's default beans for the hooks 007 replaces. An auto-configuration, as 004's
 * {@link PipelineDefaultsAutoConfiguration} is, so that {@code @ConditionalOnMissingBean} is decided
 * after every bean of the service is registered and a replacement always wins.
 */
@AutoConfiguration
public class OutcomeEventsDefaultsAutoConfiguration {

    /**
     * 005's outcome events observer: records nothing, until 007 supplies its own.
     *
     * @return the observer
     */
    @Bean
    @ConditionalOnMissingBean
    public OutcomeEventObserver outcomeEventObserver() {
        return new NoOpOutcomeEventObserver();
    }

    /**
     * 005's termination points: nothing happens at any point. Only the resilience suite supplies its own.
     *
     * @return the termination points
     */
    @Bean
    @ConditionalOnMissingBean
    public TerminationPoints terminationPoints() {
        return new NoOpTerminationPoints();
    }
}

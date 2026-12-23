package uk.gov.hmcts.cp.bulkresulting.config;

import org.springframework.boot.autoconfigure.AutoConfiguration;

/**
 * 006's default beans for the hooks 007 replaces. An auto-configuration, as 004's
 * {@link PipelineDefaultsAutoConfiguration} and 005's {@link OutcomeEventsDefaultsAutoConfiguration}
 * are, so that {@code @ConditionalOnMissingBean} is decided after every bean of the service is
 * registered and a replacement always wins.
 */
@AutoConfiguration
public class ReconcileDefaultsAutoConfiguration {
}

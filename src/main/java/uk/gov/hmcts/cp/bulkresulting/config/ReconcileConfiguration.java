package uk.gov.hmcts.cp.bulkresulting.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 006's beans. So far the start-up check of reconcile's settings; the run's beans join it as they land
 * (006 tasks.md, T021).
 */
@Configuration(proxyBeanMethods = false)
public class ReconcileConfiguration {

    /**
     * The start-up check of reconcile's settings: the context refuses to start on an inconsistent one.
     *
     * @param reconcile 006's settings
     * @param pipeline  004's settings, for the event wait
     * @return the validator, already run
     */
    @Bean
    public ReconcileSettingsValidator reconcileSettingsValidator(final ReconcileProperties reconcile,
                                                                 final PipelineProperties pipeline) {
        return new ReconcileSettingsValidator(reconcile, pipeline);
    }
}

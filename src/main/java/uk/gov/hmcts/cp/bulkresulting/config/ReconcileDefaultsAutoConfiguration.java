package uk.gov.hmcts.cp.bulkresulting.config;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import uk.gov.hmcts.cp.bulkresulting.reconcile.NoOpReconcileObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileObserver;

/**
 * 006's default beans for the hooks 007 replaces. An auto-configuration, as 004's
 * {@link PipelineDefaultsAutoConfiguration} and 005's {@link OutcomeEventsDefaultsAutoConfiguration}
 * are, so that {@code @ConditionalOnMissingBean} is decided after every bean of the service is
 * registered and a replacement always wins.
 */
@AutoConfiguration
public class ReconcileDefaultsAutoConfiguration {

    /**
     * 006's reconcile observer: records nothing, until 007 supplies its own.
     *
     * @return the observer
     */
    @Bean
    @ConditionalOnMissingBean
    public ReconcileObserver reconcileObserver() {
        return new NoOpReconcileObserver();
    }
}

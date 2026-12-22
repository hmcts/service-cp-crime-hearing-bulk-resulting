package uk.gov.hmcts.cp.bulkresulting.config;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitObserver;
import uk.gov.hmcts.cp.bulkresulting.telemetry.LoggingSubmitObserver;
import uk.gov.hmcts.cp.bulkresulting.telemetry.TemplateCheckMetrics;
import uk.gov.hmcts.cp.bulkresulting.template.port.TemplateCheckRecorder;

/**
 * 003's default beans for the observer ports 007 replaces. An auto-configuration, as 004's
 * {@code PipelineDefaultsAutoConfiguration} is, so that {@code @ConditionalOnMissingBean} is decided
 * after every bean of the service is registered and a replacement always wins.
 */
@AutoConfiguration
public class SubmitDefaultsAutoConfiguration {

    /**
     * The template check recorder: logs and counts, until 007 supplies its own.
     *
     * @param registry the meter registry
     * @return the recorder
     */
    @Bean
    @ConditionalOnMissingBean
    public TemplateCheckRecorder templateCheckRecorder(final MeterRegistry registry) {
        return new TemplateCheckMetrics(registry);
    }

    /**
     * The submit observer: writes the one submit summary line, until 007 supplies its own.
     *
     * @return the observer
     */
    @Bean
    @ConditionalOnMissingBean
    public SubmitObserver submitObserver() {
        return new LoggingSubmitObserver();
    }
}

package uk.gov.hmcts.cp.bulkresulting.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitObserver;
import uk.gov.hmcts.cp.bulkresulting.telemetry.LoggingSubmitObserver;
import uk.gov.hmcts.cp.bulkresulting.telemetry.TemplateCheckMetrics;
import uk.gov.hmcts.cp.bulkresulting.template.port.TemplateCheckRecorder;

/** 003's observer defaults give way to a bean the service, or 007, supplies (plan.md, Logging). */
@DisplayName("003's submit observer defaults (plan: Logging)")
class SubmitDefaultsAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SubmitDefaultsAutoConfiguration.class))
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new);

    @Test
    void with_no_replacement_the_defaults_should_be_the_logging_observer_and_the_metrics_recorder() {
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(SubmitObserver.class)
                    .hasSingleBean(TemplateCheckRecorder.class);
            assertThat(context).getBean(SubmitObserver.class).isInstanceOf(LoggingSubmitObserver.class);
            assertThat(context).getBean(TemplateCheckRecorder.class).isInstanceOf(TemplateCheckMetrics.class);
        });
    }

    @Test
    void a_supplied_submit_observer_should_replace_the_default() {
        final SubmitObserver supplied = mock(SubmitObserver.class);

        runner.withBean(SubmitObserver.class, () -> supplied).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(SubmitObserver.class);
            assertThat(context.getBean(SubmitObserver.class)).isSameAs(supplied);
        });
    }

    @Test
    void a_supplied_template_check_recorder_should_replace_the_default() {
        final TemplateCheckRecorder supplied = mock(TemplateCheckRecorder.class);

        runner.withBean(TemplateCheckRecorder.class, () -> supplied).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(TemplateCheckRecorder.class);
            assertThat(context.getBean(TemplateCheckRecorder.class)).isSameAs(supplied);
        });
    }
}

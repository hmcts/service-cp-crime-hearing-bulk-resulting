package uk.gov.hmcts.cp.bulkresulting.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import uk.gov.hmcts.cp.bulkresulting.cp.CpHttpClient;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.telemetry.TemplateCheckMetrics;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateChecker;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;
import uk.gov.hmcts.cp.bulkresulting.template.port.TemplateCheckRecorder;

/**
 * The template check mode is a start-up setting (003 FR-016): exactly {@code enforce}, {@code log-only}
 * or {@code off}, bound from {@code application.yaml} with its default, any other spelling stopping the
 * context; the recorder is told the mode once at start-up; 003's recorder is the default only.
 */
@DisplayName("Template check mode binding at start-up (003 FR-016)")
class TemplateValidationModeBindingTest {

    private static final String MODE = "bulkresulting.template-validation.mode=";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class,
                    SubmitDefaultsAutoConfiguration.class))
            .withUserConfiguration(Properties.class, SubmitConfiguration.class)
            .withBean(CpHttpClient.class, () -> mock(CpHttpClient.class))
            .withBean(BulkBusinessTypes.class, () -> mock(BulkBusinessTypes.class))
            .withBean(JdbcClient.class, () -> mock(JdbcClient.class))
            .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
            .withBean(ExecutorService.class, Executors::newVirtualThreadPerTaskExecutor)
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new);

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(BulkResultingProperties.class)
    static class Properties {
    }

    @ParameterizedTest
    @ValueSource(strings = {"Enforce", "log_only", "LOG-ONLY", "", "strict"})
    void a_mode_other_than_the_three_spelt_exactly_should_stop_start_up(final String mode) {
        runner.withPropertyValues(MODE + mode).run(context -> assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"enforce", "log-only", "off"})
    void each_of_the_three_modes_should_start_and_tell_the_recorder_once(final String mode) {
        final TemplateCheckRecorder recorder = mock(TemplateCheckRecorder.class);

        runner.withPropertyValues(MODE + mode).withBean(TemplateCheckRecorder.class, () -> recorder).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(TemplateChecker.class);
            assertThat(context.getBean(TemplateCheckRecorder.class)).isSameAs(recorder);
            final TemplateValidationMode bound = context.getBean(TemplateValidationMode.class);
            assertThat(bound.value()).isEqualTo(mode);
            verify(recorder, times(1)).modeInForce(bound);
            verifyNoMoreInteractions(recorder);
        });
    }

    @Test
    void with_no_mode_set_the_default_should_be_enforce_with_the_default_recorder() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(TemplateValidationMode.class)).isEqualTo(TemplateValidationMode.ENFORCE);
            assertThat(context).getBean(TemplateCheckRecorder.class).isInstanceOf(TemplateCheckMetrics.class);
        });
    }
}

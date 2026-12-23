package uk.gov.hmcts.cp.bulkresulting.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.context.annotation.Configuration;

/**
 * Start-up refuses inconsistent reconcile settings, naming the setting (006 FR-026; US6 scenario 6),
 * with the values bound from {@code application.yaml} as the service binds them.
 */
@DisplayName("Reconcile's settings checked at start-up (FR-026)")
class ReconcileSettingsValidatorTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
            .withUserConfiguration(Properties.class, ReconcileConfiguration.class);

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({ReconcileProperties.class, PipelineProperties.class})
    static class Properties {
    }

    @Test
    void the_starting_values_should_start() {
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(ReconcileSettingsValidator.class);
            final ReconcileProperties bound = context.getBean(ReconcileProperties.class);
            assertThat(bound.interval()).hasMinutes(5);
            assertThat(bound.giveUpBudget()).hasMinutes(30);
            assertThat(bound.readTimeout()).hasSeconds(10);
            assertThat(bound.readsInFlight()).isEqualTo(10);
            assertThat(bound.giveUpChecksPerRun()).isEqualTo(10);
            assertThat(bound.giveUpChecksMaxPerRun()).isEqualTo(50);
            assertThat(bound.verificationPeriod()).hasHours(24);
        });
    }

    @Test
    void a_lease_shorter_than_its_least_hold_should_stop_start_up_naming_the_setting() {
        runner.withPropertyValues("bulkresulting.reconcile.lock-at-least-for=4m").run(context -> {
            assertThat(context).as("expected the context to refuse to start").hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .hasMessageContaining("bulkresulting.reconcile.lock-at-least-for");
        });
    }

    @Test
    void a_verification_period_of_the_interval_alone_should_stop_start_up_naming_the_setting() {
        runner.withPropertyValues("bulkresulting.reconcile.verification-period=5m").run(context -> {
            assertThat(context).as("expected the context to refuse to start").hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .hasMessageContaining("bulkresulting.reconcile.verification-period");
        });
    }

    @Test
    void an_event_wait_of_zero_should_stop_start_up_naming_004s_setting() {
        runner.withPropertyValues("bulkresulting.pipeline.event-wait=0s").run(context -> {
            assertThat(context).as("expected the context to refuse to start").hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .hasMessageContaining("bulkresulting.pipeline.event-wait");
        });
    }
}

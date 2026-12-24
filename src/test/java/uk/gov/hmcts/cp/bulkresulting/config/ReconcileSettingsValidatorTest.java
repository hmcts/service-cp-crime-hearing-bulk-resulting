package uk.gov.hmcts.cp.bulkresulting.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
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

    private static final String PREFIX = "bulkresulting.reconcile.";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
            .withUserConfiguration(Properties.class, ReconcileConfiguration.Settings.class);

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
            assertThat(bound.lockAtMostFor()).as("the lease, decided in review, 24 Dec 2026")
                    .isEqualTo(Duration.ofSeconds(255));
            assertThat(bound.readTimeout()).hasSeconds(10);
            assertThat(bound.readsInFlight()).isEqualTo(10);
            assertThat(bound.giveUpChecksPerRun()).isEqualTo(10);
            assertThat(bound.giveUpChecksMaxPerRun()).isEqualTo(50);
            assertThat(bound.verificationPeriod()).hasHours(24);
        });
    }

    @Test
    void a_lease_shorter_than_its_least_hold_should_stop_start_up_naming_the_setting() {
        runner.withPropertyValues("bulkresulting.reconcile.lock-at-least-for=255s").run(context -> {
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
    void the_quickstarts_short_timings_should_start() {
        runner.withPropertyValues("bulkresulting.reconcile.interval=2m", "bulkresulting.reconcile.lock-at-most-for=110s",
                "bulkresulting.reconcile.lock-at-least-for=5s", "bulkresulting.reconcile.run-margin=5s",
                "bulkresulting.reconcile.read-timeout=3s", "bulkresulting.reconcile.give-up-checks-max-per-run=10")
                .run(context -> assertThat(context).hasNotFailed());
    }

    /** Each duration bound at zero is refused under its own name, so no two settings are swapped. */
    @ParameterizedTest
    @ValueSource(strings = {"interval", "give-up-budget", "lock-at-most-for", "lock-at-least-for", "run-margin",
        "connect-timeout", "read-timeout", "verification-period"})
    void a_zero_duration_should_stop_start_up_naming_that_setting(final String setting) {
        runner.withPropertyValues(PREFIX + setting + "=0s").run(context -> {
            assertThat(context).as("expected the context to refuse to start").hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .hasMessage(PREFIX + setting + " must be positive");
        });
    }

    @Test
    void fewer_reads_in_flight_should_stop_start_up_on_the_worst_case_run() {
        // ceil(150 / 9) = 17 rounds x 13 s + 30 s = 251 s, past 4 min 15 s - 30 s = 225 s.
        runner.withPropertyValues(PREFIX + "reads-in-flight=9").run(context -> {
            assertThat(context).as("expected the context to refuse to start").hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .hasMessageStartingWith(PREFIX + "lock-at-most-for must be at least run-margin + the worst-case run");
        });
    }

    @Test
    void more_checks_per_run_than_the_most_should_stop_start_up_naming_the_setting() {
        runner.withPropertyValues(PREFIX + "give-up-checks-per-run=51").run(context -> {
            assertThat(context).as("expected the context to refuse to start").hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .hasMessage(PREFIX + "give-up-checks-per-run must not exceed give-up-checks-max-per-run");
        });
    }

    @Test
    void a_most_checks_per_run_below_the_least_should_stop_start_up_naming_the_least() {
        runner.withPropertyValues(PREFIX + "give-up-checks-max-per-run=9").run(context -> {
            assertThat(context).as("expected the context to refuse to start").hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .hasMessage(PREFIX + "give-up-checks-per-run must not exceed give-up-checks-max-per-run");
        });
    }

    @Test
    void a_most_checks_per_run_past_the_window_should_stop_start_up_on_the_worst_case_run() {
        // ceil(200 / 10) = 20 rounds x 13 s + 30 s = 290 s, past 225 s.
        runner.withPropertyValues(PREFIX + "give-up-checks-max-per-run=100").run(context -> {
            assertThat(context).as("expected the context to refuse to start").hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .hasMessageStartingWith(PREFIX + "lock-at-most-for must be at least run-margin + the worst-case run");
        });
    }

    @Test
    void a_longer_read_timeout_should_stop_start_up_on_the_worst_case_run() {
        // 15 rounds x (2 s + 11 s + 1 s) + 30 s = 240 s, past 225 s.
        runner.withPropertyValues(PREFIX + "read-timeout=11s").run(context -> {
            assertThat(context).as("expected the context to refuse to start").hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .hasMessageStartingWith(PREFIX + "lock-at-most-for must be at least run-margin + the worst-case run");
        });
    }

    @Test
    void a_give_up_budget_as_long_as_the_event_wait_should_stop_start_up_naming_the_budget() {
        runner.withPropertyValues(PREFIX + "give-up-budget=60s").run(context -> {
            assertThat(context).as("expected the context to refuse to start").hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .hasMessage(PREFIX + "give-up-budget must exceed bulkresulting.pipeline.event-wait");
        });
    }

    @Test
    void a_zero_count_should_fail_binding_naming_the_setting() {
        runner.withPropertyValues(PREFIX + "reads-in-flight=0").run(context -> {
            assertThat(context).as("expected the context to refuse to start").hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(BindValidationException.class)
                    .rootCause().hasMessageContaining("readsInFlight");
        });
    }

    @Test
    void a_blank_duration_should_fail_binding_naming_the_setting() {
        runner.withPropertyValues(PREFIX + "interval=").run(context -> {
            assertThat(context).as("expected the context to refuse to start").hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(BindValidationException.class)
                    .rootCause().hasMessageContaining("interval");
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

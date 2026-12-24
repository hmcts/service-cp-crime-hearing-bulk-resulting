package uk.gov.hmcts.cp.bulkresulting.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The authorisation filter cannot be switched off: it is the service's only bulk permission check, as
 * the pipeline does not re-check (004 FR-018). {@code application.yaml} sets {@code authz.http.enabled}
 * to {@code true} with no environment switch, and any other value stops start-up.
 */
@DisplayName("Authorisation filter cannot be switched off")
class AuthorisationRequiredTest {

    private final ApplicationContextRunner withApplicationYaml = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(AuthorisationRequired.class);

    private final ApplicationContextRunner withoutApplicationYaml = new ApplicationContextRunner()
            .withUserConfiguration(AuthorisationRequired.class);

    @Test
    void application_yaml_should_switch_the_filter_on_with_the_one_value_the_library_accepts() {
        withApplicationYaml.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(AuthorisationRequired.class);
            assertThat(context.getEnvironment().getProperty(AuthorisationRequired.PROPERTY)).isEqualTo("true");
        });
    }

    @Test
    void the_old_authz_enabled_switch_should_no_longer_turn_the_filter_off() {
        withApplicationYaml.withPropertyValues("AUTHZ_ENABLED=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getEnvironment().getProperty(AuthorisationRequired.PROPERTY)).isEqualTo("true");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "FALSE", "no", "yes", "on", "1", ""})
    void a_filter_switched_off_should_stop_start_up_naming_the_setting(final String value) {
        withApplicationYaml.withPropertyValues(AuthorisationRequired.PROPERTY + "=" + value).run(context ->
                assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining(AuthorisationRequired.PROPERTY));
    }

    @Test
    void a_missing_setting_should_stop_start_up() {
        withoutApplicationYaml.run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(AuthorisationRequired.PROPERTY));
    }

    @Test
    void a_value_that_is_not_a_boolean_should_stop_start_up_naming_the_setting() {
        withApplicationYaml.withPropertyValues(AuthorisationRequired.PROPERTY + "=maybe")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining(AuthorisationRequired.PROPERTY));
    }
}

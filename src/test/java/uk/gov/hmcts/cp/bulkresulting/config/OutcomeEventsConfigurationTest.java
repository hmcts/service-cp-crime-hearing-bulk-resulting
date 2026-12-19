package uk.gov.hmcts.cp.bulkresulting.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

class OutcomeEventsConfigurationTest {

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "   ")
    void events_enabled_against_a_native_broker_without_a_url_should_refuse_start_up(final String url) {
        assertThatThrownBy(() -> OutcomeEventsConfiguration.requireBrokerUrl("native", url))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("spring.artemis.broker-url");
    }

    @Test
    void a_set_url_or_an_embedded_broker_should_start() {
        assertThatCode(() -> OutcomeEventsConfiguration.requireBrokerUrl("native", "tcp://broker.invalid:61616"))
                .doesNotThrowAnyException();
        assertThatCode(() -> OutcomeEventsConfiguration.requireBrokerUrl("embedded", null)).doesNotThrowAnyException();
    }

    @Test
    void the_mode_should_default_to_native_when_unset() {
        assertThatThrownBy(() -> new OutcomeEventsConfiguration(new MockEnvironment()))
                .isInstanceOf(IllegalStateException.class);
        assertThatCode(() -> new OutcomeEventsConfiguration(new MockEnvironment()
                .withProperty("spring.artemis.broker-url", "tcp://broker.invalid:61616"))).doesNotThrowAnyException();
    }
}

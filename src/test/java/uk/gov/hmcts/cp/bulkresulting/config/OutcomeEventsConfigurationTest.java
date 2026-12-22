package uk.gov.hmcts.cp.bulkresulting.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import jakarta.jms.ConnectionFactory;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.jms.config.SimpleJmsListenerEndpoint;
import org.springframework.jms.connection.CachingConnectionFactory;
import org.springframework.jms.listener.DefaultMessageListenerContainer;
import org.springframework.mock.env.MockEnvironment;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpOutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;

class OutcomeEventsConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(OutcomeEventsDefaultsAutoConfiguration.class));

    private static ConnectionFactory listenedThrough(final ConnectionFactory given) {
        final OutcomeEventsConfiguration configuration = new OutcomeEventsConfiguration(new MockEnvironment()
                .withProperty("spring.artemis.broker-url", "tcp://broker:61616"));
        final SimpleJmsListenerEndpoint endpoint = new SimpleJmsListenerEndpoint();
        endpoint.setId("synthetic");
        endpoint.setDestination("public.event");
        endpoint.setMessageListener(message -> {
        });
        final DefaultMessageListenerContainer container = configuration.publicEventsContainerFactory(given)
                .createListenerContainer(endpoint);
        return container.getConnectionFactory();
    }

    @Test
    void the_listener_should_take_the_target_of_a_caching_connection_factory() {
        final ConnectionFactory target = mock(ConnectionFactory.class);

        assertThat(listenedThrough(new CachingConnectionFactory(target))).isSameAs(target);
    }

    @Test
    void the_listener_should_take_a_plain_connection_factory_unchanged() {
        final ConnectionFactory plain = mock(ConnectionFactory.class);

        assertThat(listenedThrough(plain)).isSameAs(plain);
    }

    @Test
    void with_no_observer_of_its_own_the_context_should_hold_the_no_op_default() {
        runner.run(context -> assertThat(context).hasSingleBean(OutcomeEventObserver.class)
                .getBean(OutcomeEventObserver.class).isInstanceOf(NoOpOutcomeEventObserver.class));
    }

    @Test
    void a_supplied_observer_should_replace_the_default() {
        final OutcomeEventObserver supplied = new OutcomeEventObserver() {
        };

        runner.withBean(OutcomeEventObserver.class, () -> supplied).run(context -> {
            assertThat(context).hasSingleBean(OutcomeEventObserver.class);
            assertThat(context.getBean(OutcomeEventObserver.class)).isSameAs(supplied);
        });
    }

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

    @ParameterizedTest
    @ValueSource(strings = {"PT17S", "PT10S"})
    void a_read_claim_not_outlasting_one_read_should_refuse_start_up(final String claim) {
        assertThatThrownBy(() -> OutcomeEventsConfiguration.requireReadClaim(Duration.parse(claim),
                Duration.ofSeconds(2), Duration.ofSeconds(15)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("bulkresulting.events.read-claim");
    }

    @Test
    void the_applier_queue_capacity_should_be_bound_and_refused_when_not_positive() {
        final ApplicationContextRunner properties = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
                .withUserConfiguration(EventsProperties.class)
                .withPropertyValues("bulkresulting.events.sweep-interval=1m",
                        "bulkresulting.events.max-failed-applications=5", "bulkresulting.events.sweep-batch-size=100",
                        "bulkresulting.events.applier-parallelism=4", "bulkresulting.events.redelivery-pause-cap=30s",
                        "bulkresulting.events.read-claim=1m", "bulkresulting.events.lock-timeout=2s",
                        "bulkresulting.events.idle-in-transaction-timeout=10s");

        properties.withPropertyValues("bulkresulting.events.applier-queue-capacity=1000").run(context ->
                assertThat(context.getBean(OutcomeEventsProperties.class).applierQueueCapacity()).isEqualTo(1000));
        properties.withPropertyValues("bulkresulting.events.applier-queue-capacity=0").run(context ->
                assertThat(context).hasFailed().getFailure().rootCause().hasMessageContaining("applierQueueCapacity"));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(OutcomeEventsProperties.class)
    static class EventsProperties {
    }

    @Test
    void a_read_claim_outlasting_one_read_should_start() {
        assertThatCode(() -> OutcomeEventsConfiguration.requireReadClaim(Duration.ofSeconds(18), Duration.ofSeconds(2),
                Duration.ofSeconds(15))).doesNotThrowAnyException();
    }
}

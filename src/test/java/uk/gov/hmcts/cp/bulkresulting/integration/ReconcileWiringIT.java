package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.Application;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.UnreachableUnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.WaitAgainExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DispatchGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.OutcomeSource;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.scheduling.ReconcileScheduler;
import uk.gov.hmcts.cp.bulkresulting.support.EmbeddedBroker;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * 006 User Story 1's wiring (FR-001; US6 scenario 4; with {@code ExpiredWaitIT}, 004 plan.md's
 * {@code ExpiredWaitWiringIT} cases): the service's context, with 005's events enabled on a broker
 * outside it, holds exactly one {@link ExpiredWaitRule}, 006's, and one {@link UnconfirmedMove}, 006's
 * store, so neither of 004's defaults is a bean; with 005's outcome source active, dispatch {@code on}
 * starts, which 004's start-up refuses while any of its defaults is in place; and with dispatch
 * {@code off} reconcile's scheduler still takes the lease and runs, sending no command. Every fixture is
 * synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.events.enabled=true", "spring.artemis.mode=native",
    "bulkresulting.events.sweep-interval=1h", "bulkresulting.pipeline.dispatch=off",
    "bulkresulting.pipeline.poll-interval=1h"})
class ReconcileWiringIT {

    private static final Duration PATIENCE = Duration.ofSeconds(30);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());

    private static EmbeddedBroker broker;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private JdbcClient jdbc;

    @BeforeAll
    static void startDependencies() throws Exception {
        WIREMOCK.start();
        broker = EmbeddedBroker.start();
        broker.provisionSubscription();
    }

    @AfterAll
    static void stopDependencies() throws Exception {
        WIREMOCK.stop();
        broker.stop();
    }

    @DynamicPropertySource
    static void dependencies(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> Loopback.baseUrl(WIREMOCK));
        registry.add("spring.artemis.broker-url", () -> broker.url());
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
    }

    /** Asserts the expired-wait pair is 006's, and that 004's defaults are not beans. */
    private static void assertReconcilePair(final ApplicationContext wired) {
        final Map<String, ExpiredWaitRule> rules = wired.getBeansOfType(ExpiredWaitRule.class);
        assertThat(rules.values()).as("exactly one expired-wait rule").singleElement()
                .as("expected ReconcileExpiredWaitRule").isInstanceOf(ReconcileExpiredWaitRule.class);
        final Map<String, UnconfirmedMove> moves = wired.getBeansOfType(UnconfirmedMove.class);
        assertThat(moves.values()).as("exactly one move to UNCONFIRMED").singleElement()
                .as("expected JdbcReconcileStore").isInstanceOf(JdbcReconcileStore.class)
                .as("the reconcile store itself").isSameAs(wired.getBean(ReconcileStore.class));
        assertThat(wired.getBeansOfType(WaitAgainExpiredWaitRule.class)).as("004's default rule is no bean").isEmpty();
        assertThat(wired.getBeansOfType(UnreachableUnconfirmedMove.class)).as("004's default move is no bean")
                .isEmpty();
    }

    @Test
    @DisplayName("One expired-wait rule and one move, both 006's; neither of 004's defaults is a bean")
    void the_context_should_hold_reconciles_expired_wait_pair_only() {
        assertReconcilePair(context);
    }

    @Test
    @DisplayName("With 005's outcome source active, dispatch on starts and opens")
    @SuppressWarnings("PMD.CloseResource") // the context is closed in finally
    void dispatch_on_should_start_with_reconciles_pair_and_an_active_outcome_source() {
        final AtomicReference<ConfigurableApplicationContext> started = new AtomicReference<>();
        try {
            assertThatCode(() -> started.set(new SpringApplicationBuilder(Application.class).run(
                    "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                    "--spring.datasource.username=" + POSTGRES.getUsername(),
                    "--spring.datasource.password=" + POSTGRES.getPassword(),
                    "--spring.artemis.mode=native", "--spring.artemis.broker-url=" + broker.url(),
                    "--bulkresulting.events.enabled=true", "--bulkresulting.events.sweep-interval=1h",
                    "--bulkresulting.pipeline.dispatch=on", "--bulkresulting.pipeline.poll-interval=1h",
                    "--bulkresulting.cp.base-url=" + Loopback.baseUrl(WIREMOCK), "--server.port=0",
                    "--" + Loopback.SERVER_ADDRESS_PROPERTY + "=" + Loopback.ADDRESS,
                    "--logging.level.org.apache.activemq=WARN")))
                    .as("dispatch on starts with 006's pair and 005's source").doesNotThrowAnyException();
            final ConfigurableApplicationContext on = started.get();
            assertReconcilePair(on);
            await().atMost(PATIENCE).until(() -> on.getBean(OutcomeSource.class).active());
            assertThat(on.getBean(DispatchGate.class).open()).as("dispatch on opens once the source is active")
                    .isTrue();
        } finally {
            if (started.get() != null) {
                started.get().close();
            }
        }
    }

    @Test
    @DisplayName("With dispatch off, the scheduler still takes the lease and runs, sending nothing (US6 scenario 4)")
    void dispatch_off_should_leave_reconciles_firing_running() {
        jdbc.sql("DELETE FROM bulk_job_lock").update();
        assertThat(context.getBean(DispatchGate.class).open()).as("dispatch off").isFalse();

        context.getBean(ReconcileScheduler.class).fire();

        assertThat(jdbc.sql("""
                        SELECT count(*) FROM bulk_job_lock
                        WHERE name = :name AND locked_at > clock_timestamp() - interval '1 minute'""")
                .param("name", RunLease.NAME).query(Integer.class).single())
                .as("the lease taken by this firing").isEqualTo(1);
        assertThat(WIREMOCK.findAll(postRequestedFor(anyUrl()))).as("no POST to any stub").isEmpty();
    }
}

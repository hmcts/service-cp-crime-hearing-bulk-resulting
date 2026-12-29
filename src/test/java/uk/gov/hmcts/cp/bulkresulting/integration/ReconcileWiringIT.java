package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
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
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.UnreachableUnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.WaitAgainExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DispatchGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.OutcomeSource;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RowDecision;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLock;
import uk.gov.hmcts.cp.bulkresulting.reconcile.UnconfirmedRow;
import uk.gov.hmcts.cp.bulkresulting.scheduling.ReconcileScheduler;
import uk.gov.hmcts.cp.bulkresulting.support.EmbeddedBroker;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineInvariants;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 006 User Story 1's wiring (FR-001; US6 scenario 4; with {@code ExpiredWaitIT}, 004 plan.md's
 * {@code ExpiredWaitWiringIT} cases): the service's context, with 005's events enabled on a broker
 * outside it, holds exactly one {@link ExpiredWaitRule}, 006's, and one {@link UnconfirmedMove}, 006's
 * store, so neither of 004's defaults is a bean; with 005's outcome source active, dispatch {@code on}
 * starts, which 004's start-up refuses while any of its defaults is in place; and with dispatch
 * {@code off} reconcile's scheduler still takes the lease and runs, sending no command, and settles an
 * UNCONFIRMED row from hearing's record (User Story 2). The suite's cap is 5, below the default 10, so
 * that the store bean is seen to take its cap from the settings (US4 scenario 10). Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.events.enabled=true", "spring.artemis.mode=native",
    "bulkresulting.events.sweep-interval=1h", "bulkresulting.pipeline.dispatch=off",
    "bulkresulting.pipeline.poll-interval=1h", "bulkresulting.inflight.max-hearings=5"})
class ReconcileWiringIT {

    private static final Duration PATIENCE = Duration.ofSeconds(30);
    /** The suite's {@code bulkresulting.inflight.max-hearings}. */
    private static final int CAP = 5;
    private static final UUID SETTLE_BULK = UUID.fromString("b0000000-0000-4000-8000-000000000d01");
    private static final UUID SETTLE_HEARING = UUID.fromString("a0000000-0000-4000-8000-000000000d01");
    private static final UUID SETTLE_SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777d01");
    private static final UUID SETTLE_COURT = UUID.fromString("11111111-1111-4111-8111-111111111d01");
    private static final UUID SETTLE_CASE = UUID.fromString("ca000000-0000-4000-8000-000000000d01");
    private static final UUID SETTLE_DEFENDANT = UUID.fromString("d0000000-0000-4000-8000-000000000d01");
    private static final UUID SETTLE_OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000d01");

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
    // A lambda, not broker::url: the broker is started after registration, and a method reference would bind null.
    @SuppressWarnings("PMD.LambdaCanBeMethodReference")
    static void dependencies(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> Loopback.baseUrl(WIREMOCK));
        registry.add("spring.artemis.broker-url", () -> broker.url());
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
        PipelineRows.clear(jdbc);
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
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
    void dispatch_on_should_start_with_reconciles_pair_and_an_active_outcome_source() {
        final AtomicReference<ConfigurableApplicationContext> started = new AtomicReference<>();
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
        try (ConfigurableApplicationContext on = started.get()) {
            assertReconcilePair(on);
            await().atMost(PATIENCE).until(() -> on.getBean(OutcomeSource.class).active());
            assertThat(on.getBean(DispatchGate.class).open()).as("dispatch on opens once the source is active")
                    .isTrue();
        }
    }

    /** An IN_PROGRESS row holding the slot given. */
    private void holdSlot(final int slot) {
        final UUID holder = UUID.randomUUID();
        PipelineRows.row(jdbc, holder, "IN_PROGRESS", "DRAFT_SENT", "next_attempt_at = now() + interval '1 hour'");
        jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :s")
                .param("b", PipelineRows.BULK).param("h", holder).param("s", slot).update();
        jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :s WHERE hearing_id = :h")
                .param("s", slot).param("h", holder).update();
    }

    @Test
    @DisplayName("The store bean's cap is bulkresulting.inflight.max-hearings: with slots 1 to 5 held under a cap of 5, "
            + "a resume takes none of the free slots above it (US4 scenario 10)")
    void the_wired_store_should_take_no_slot_above_the_configured_cap() {
        jdbc.sql("DELETE FROM bulk_job_lock").update();
        PipelineRows.batch(jdbc, "NOT_PRESENT");
        for (int slot = 1; slot <= CAP; slot++) {
            holdSlot(slot);
        }
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NULL AND token_id > :cap")
                .param("cap", CAP).query(Integer.class).single()).as("free slots above the cap").isPositive();
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "UNCONFIRMED", "ATTENDANCE_SENT", "version_read = 3, next_attempt_at = NULL, "
                + "confirmed_defendant_ids = '{" + PipelineRows.D1 + "}', first_unconfirmed_at = now() - interval "
                + "'5 minutes', last_unconfirmed_at = now() - interval '5 minutes'");
        jdbc.sql("""
                        INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
                        VALUES (:h, CAST(:d AS date), 4, :b)""")
                .param("h", hearing).param("d", PipelineRows.DAY).param("b", PipelineRows.BULK).update();
        final ReconcileStore store = context.getBean(ReconcileStore.class);
        final UnconfirmedRow read = store.unconfirmed().getFirst();
        final RunLock lock = context.getBean(RunLock.class);
        final RunLease lease = lock.acquire().orElseThrow();

        final boolean resumed = store.resume(lease, read, new RowDecision.Resume(Step.ATTENDANCE_SENT));

        lock.release(lease);
        assertThat(resumed).as("resumed, waiting for a slot").isTrue();
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS")
                .containsEntry("inflight_slot", null);
        PipelineInvariants.check(jdbc, CAP);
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

    @Test
    @DisplayName("With dispatch off, a reconcile run settles an UNCONFIRMED row from hearing's record (US2)")
    void dispatch_off_should_still_settle_an_unconfirmed_row() {
        jdbc.sql("DELETE FROM bulk_job_lock").update();
        jdbc.sql("DELETE FROM bulk_resulting_hearing WHERE bulk_id = :b").param("b", SETTLE_BULK).update();
        jdbc.sql("DELETE FROM bulk_resulting WHERE bulk_id = :b").param("b", SETTLE_BULK).update();
        jdbc.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode)
                        VALUES (:b, :u, 'hash', :c, DATE '2026-12-01', DATE '2026-12-01', CAST('[{}]' AS jsonb),
                                'NOT_PRESENT', CAST('{"firstName": "Synthetic"}' AS jsonb), 'IN_PROGRESS', 1,
                                'enforce')""")
                .param("b", SETTLE_BULK).param("u", SETTLE_SUBMITTER).param("c", SETTLE_COURT).update();
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, first_unconfirmed_at, last_unconfirmed_at,
                                                            row_version)
                        VALUES (:b, :h, 'UNCONFIRMED', 'SHARE_SENT', 1, 3, CAST(:t AS jsonb),
                                now() - interval '5 minutes', now() - interval '5 minutes', 3)""")
                .param("b", SETTLE_BULK).param("h", SETTLE_HEARING).param("t", """
                        [{"caseId": "%s", "defendants": [{"defendantId": "%s", "offenceIds": ["%s"]}]}]"""
                        .formatted(SETTLE_CASE, SETTLE_DEFENDANT, SETTLE_OFFENCE)).update();
        WIREMOCK.stubFor(get(urlPathEqualTo("/hearing-query-api/query/api/rest/hearing/hearings/" + SETTLE_HEARING
                + "/2026-12-01/share-results")).withHeader("CJSCPPUID", equalTo(SETTLE_SUBMITTER.toString()))
                .willReturn(okJson("""
                        {"resultLines": [{"resultLineId": "%s", "offenceId": "%s", "sharedDate": "2026-12-01"}]}"""
                        .formatted(ResultLineIds.lineId(SETTLE_BULK, SETTLE_HEARING, SETTLE_OFFENCE, 0),
                                SETTLE_OFFENCE))));
        assertThat(context.getBean(DispatchGate.class).open()).as("dispatch off").isFalse();

        context.getBean(ReconcileScheduler.class).fire();

        assertThat(jdbc.sql("SELECT status FROM bulk_resulting_hearing WHERE hearing_id = :h")
                .param("h", SETTLE_HEARING).query(String.class).single()).as("settled while dispatch is off")
                .isEqualTo("SUCCESS");
        assertThat(jdbc.sql("SELECT status FROM bulk_resulting WHERE bulk_id = :b").param("b", SETTLE_BULK)
                .query(String.class).single()).isEqualTo("COMPLETED");
        assertThat(WIREMOCK.findAll(postRequestedFor(anyUrl()))).as("no POST to any stub").isEmpty();
    }
}

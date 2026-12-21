package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D1;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D2;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import jakarta.jms.TextMessage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jms.config.JmsListenerEndpointRegistry;
import org.springframework.jms.core.JmsTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.Application;
import uk.gov.hmcts.cp.bulkresulting.config.OutcomeEventsConfiguration;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEventKey;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeEventApplier;
import uk.gov.hmcts.cp.bulkresulting.events.jms.HearingOutcomeListener;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpTerminationPoints;
import uk.gov.hmcts.cp.bulkresulting.events.port.TerminationPoints;
import uk.gov.hmcts.cp.bulkresulting.events.port.TerminationPoints.Point;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.OutcomeSource;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.EmbeddedBroker;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 005 User Story 4 (scenarios 2, 3, 6 and 7; SC-003, SC-004) and User Story 5 scenario 3, against a real
 * PostgreSQL, an Artemis broker outside the instances (it keeps their messages while they stop) and
 * WireMock for the STATE "207" read. Each "instance" is a whole application context of the service on
 * the one database and broker; one is stopped at each of plan.md's termination points by the suite's
 * {@link TerminationPoints} bean, which stops its listener and throws out of the point, so nothing after
 * the point happens on it, and the context is then closed. A restarted instance is a new context. Every
 * fixture is synthetic.
 */
@Testcontainers
class OutcomeResilienceIT {

    private static final String SAVED = "public.hearing.draft-result-saved";
    private static final String SUCCESS = "public.events.hearing.hearing-resulted-success";
    private static final String MANAGE = "public.hearing.manage-results-failed";
    private static final String SHARE_FAILED = "public.hearing.share-results-failed";
    private static final String APPLIED = "APPLIED";
    private static final String RECEIVED = "RECEIVED";
    private static final String STATE = "state";
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final String BODY_MARKER = "SYNTHETIC-BODY-MARKER";
    private static final String HELD_READ = "held-read";
    private static final Duration PATIENCE = Duration.ofSeconds(20);
    private static final UUID OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    private static final UUID CLERK = UUID.fromString("99999999-9999-4999-8999-999999999991");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static final HeldRead HELD = new HeldRead();
    static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions().extensions(HELD));

    private static EmbeddedBroker broker;
    private static JdbcClient jdbc;

    private final List<Instance> instances = new ArrayList<>();

    @BeforeAll
    static void startDependencies() throws Exception {
        WIREMOCK.start();
        broker = EmbeddedBroker.start();
        broker.provisionSubscription();
        final DriverManagerDataSource dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        jdbc = JdbcClient.create(dataSource);
    }

    @AfterAll
    static void stopDependencies() throws Exception {
        WIREMOCK.stop();
        broker.stop();
    }

    @BeforeEach
    void reset() throws Exception {
        WIREMOCK.resetAll();
        HELD.reset();
        broker.purge();
        PipelineRows.clear(jdbc);
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
        PipelineRows.batch(jdbc, "NOT_PRESENT");
    }

    @AfterEach
    void stopInstances() {
        instances.forEach(Instance::close);
    }

    // ---------------------------------------------------------------- instances

    /** An instance with no termination point. */
    private Instance start() {
        return start(new NoOpTerminationPoints());
    }

    /** An instance of the service on the suite's database, broker and WireMock, listening once started. */
    @SuppressWarnings("PMD.CloseResource") // each context is closed by stopInstances after the test, or by the test
    private Instance start(final TerminationPoints points) {
        final ConfigurableApplicationContext context = new SpringApplicationBuilder(Application.class)
                .initializers(created -> created.getBeanFactory().registerSingleton("terminationPoints", points))
                .run("--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword(),
                        "--spring.artemis.mode=native", "--spring.artemis.broker-url=" + broker.url(),
                        "--bulkresulting.events.enabled=true", "--bulkresulting.events.sweep-interval=1h",
                        "--bulkresulting.events.sweep-batch-size=3", "--bulkresulting.events.redelivery-pause-cap=10ms",
                        "--bulkresulting.events.read-claim=10s", "--bulkresulting.pipeline.poll-interval=1h",
                        "--bulkresulting.pipeline.connect-timeout=500ms", "--bulkresulting.pipeline.read-timeout=5s",
                        "--bulkresulting.cp.base-url=" + Loopback.baseUrl(WIREMOCK), "--server.port=0",
                        "--" + Loopback.SERVER_ADDRESS_PROPERTY + "=" + Loopback.ADDRESS,
                        "--logging.level.org.apache.activemq=WARN");
        final Instance instance = new Instance(context);
        instances.add(instance);
        if (points instanceof StopAt stopAt) {
            stopAt.stopListening = instance::stopListening;
        }
        await().atMost(PATIENCE).until(instance::listening);
        return instance;
    }

    /** One instance of the service. */
    private record Instance(ConfigurableApplicationContext context) {

        boolean listening() {
            return context.getBean(OutcomeSource.class).active();
        }

        void stopListening() {
            context.getBean(JmsListenerEndpointRegistry.class).getListenerContainer("hearingOutcomes").stop();
        }

        void sweep() {
            context.getBean(OutcomeEventsConfiguration.ScheduledSweep.class).run();
        }

        OutcomeEventApplier applier() {
            return context.getBean(OutcomeEventApplier.class);
        }

        void close() {
            if (context.isActive()) {
                context.close();
            }
        }
    }

    /** The instance stopping: thrown out of the point it stopped at, past every catch of the service. */
    private static final class InstanceStopped extends Error {

        private static final long serialVersionUID = 1L;

        InstanceStopped(final Point point) {
            super("The instance stopped at " + point, null, false, false);
        }
    }

    /**
     * The suite's termination points: the first time the named point is reached, the instance's listener
     * is stopped, so it takes no further message, and {@link InstanceStopped} is thrown out of the point,
     * so nothing after it happens and an open transaction rolls back, as when the process ends there.
     */
    private static final class StopAt implements TerminationPoints {

        private final Point point;
        private final Point held;
        private final CountDownLatch stopped = new CountDownLatch(1);
        private final AtomicBoolean fired = new AtomicBoolean();
        private volatile Runnable stopListening = () -> {};

        StopAt(final Point point) {
            this(point, null);
        }

        /**
         * Stops at {@code point}; a thread reaching {@code held} first waits there until the stop, then stops
         * too, so what it was doing never commits (an applier worker overtaken by the process ending).
         */
        StopAt(final Point point, final Point held) {
            this.point = point;
            this.held = held;
        }

        @Override
        public void reached(final Point reached) {
            if (reached == point && fired.compareAndSet(false, true)) {
                stopListening.run();
                stopped.countDown();
                throw new InstanceStopped(point);
            }
            if (reached == held && held != null) {
                try {
                    stopped.await(PATIENCE.toSeconds(), TimeUnit.SECONDS);
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                throw new InstanceStopped(held);
            }
        }

        boolean awaitStopped() throws InterruptedException {
            return stopped.await(PATIENCE.toSeconds(), TimeUnit.SECONDS);
        }
    }

    /** Holds a stubbed read until the test releases it: the read under way while another instance tries. */
    private static final class HeldRead implements ResponseDefinitionTransformerV2 {

        private volatile CountDownLatch started = new CountDownLatch(1);
        private volatile CountDownLatch released = new CountDownLatch(1);

        void reset() {
            started = new CountDownLatch(1);
            released = new CountDownLatch(1);
        }

        @Override
        public ResponseDefinition transform(final ServeEvent serveEvent) {
            started.countDown();
            try {
                if (!released.await(PATIENCE.toSeconds(), TimeUnit.SECONDS)) {
                    throw new IllegalStateException("The held read was never released");
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("The held read was interrupted", interrupted);
            }
            return serveEvent.getResponseDefinition();
        }

        @Override
        public boolean applyGlobally() {
            return false;
        }

        @Override
        public String getName() {
            return HELD_READ;
        }
    }

    // ---------------------------------------------------------------- fixtures

    private static void publish(final UUID eventId, final String name, final String correlation,
                                final String payload) {
        send(name, """
                {"_metadata": {"id": "%s", "name": "%s", "correlation": {"client": "%s"}}%s}"""
                .formatted(eventId, name, correlation, payload));
    }

    private static void send(final String name, final String text) {
        final JmsTemplate jms = new JmsTemplate(broker.connectionFactory());
        jms.setPubSubDomain(true);
        jms.send(HearingOutcomeListener.DESTINATION, session -> {
            final TextMessage message = session.createTextMessage(text);
            message.setStringProperty("CPPNAME", name);
            return message;
        });
    }

    private static String hearingPayload(final UUID hearing) {
        return ", \"hearingId\": \"%s\"".formatted(hearing);
    }

    private static String state207(final UUID hearing) {
        return (", \"hearingId\": \"%s\", \"error\": {\"type\": \"STATE\", \"code\": \"207\", "
                + "\"reason\": \"Synthetic free text\"}, \"info\": {\"hearingDay\": \"2026-12-01\"}")
                .formatted(hearing);
    }

    /** The share success for a row's attempt-1 share. */
    private static UUID publishSuccess(final UUID hearing) {
        final UUID eventId = UUID.randomUUID();
        publish(eventId, SUCCESS, PipelineRows.shareId(hearing), hearingPayload(hearing));
        return eventId;
    }

    /** A row whose attempt-1 share is recorded as sent, holding the given slot. */
    private static void sentShare(final UUID hearing, final int slot) {
        final String share = PipelineRows.shareId(hearing);
        PipelineRows.row(jdbc, hearing, IN_PROGRESS, "SHARE_SENT", "command_correlation_id = '" + share
                + "', share_correlation_ids = ARRAY['" + share + "'], confirmed_defendant_ids = '{" + D1 + "," + D2
                + "}', version_read = 3, attempts = 1, step_started_at = now(), "
                + "next_attempt_at = now() + interval '1 minute'");
        jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :s")
                .param("b", BULK).param("h", hearing).param("s", slot).update();
        jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :s WHERE hearing_id = :h").param("s", slot)
                .param("h", hearing).update();
    }

    /** A row whose attempt-1 save is recorded as sent, at version read 3. */
    private static void sentSave(final UUID hearing) {
        PipelineRows.row(jdbc, hearing, IN_PROGRESS, "DRAFT_SENT", "command_correlation_id = '"
                + PipelineRows.saveId(hearing) + "', version_read = 3, attempts = 1, step_started_at = now(), "
                + "next_attempt_at = now() + interval '1 minute'");
    }

    private static Map<String, Object> kept(final UUID eventId) {
        return jdbc.sql("""
                        SELECT state, reason, failure_count, read_claim_token IS NOT NULL AS claimed
                        FROM bulk_event_inbox WHERE event_id = :e""")
                .param("e", eventId).query().singleRow();
    }

    private static int keptCount() {
        return jdbc.sql("SELECT count(*) FROM bulk_event_inbox").query(Integer.class).single();
    }

    private static boolean isApplied(final UUID eventId) {
        return jdbc.sql("SELECT count(*) FROM bulk_event_inbox WHERE event_id = :e AND state = 'APPLIED'")
                .param("e", eventId).query(Integer.class).single() == 1;
    }

    private static Map<String, Object> row(final UUID hearing) {
        return PipelineRows.read(jdbc, hearing);
    }

    private static int version(final UUID hearing) {
        return (Integer) row(hearing).get("row_version");
    }

    private static boolean holdsSlot(final UUID hearing) {
        return jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id = :h").param("h", hearing)
                .query(Integer.class).single() == 1;
    }

    private static List<Map<String, Object>> owner(final UUID hearing) {
        return jdbc.sql("SELECT version_written, bulk_id FROM bulk_draft_owner WHERE hearing_id = :h")
                .param("h", hearing).query().listOfRows();
    }

    private static String batch() {
        return jdbc.sql("SELECT status || ':' || done_count || ':' || failed_count FROM bulk_resulting "
                + "WHERE bulk_id = :b").param("b", BULK).query(String.class).single();
    }

    private static void allDue() {
        jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now() WHERE state = 'RECEIVED'").update();
    }

    private static void awaitAcknowledged() {
        await().atMost(PATIENCE).until(() -> broker.waiting() == 0);
    }

    private static void sharedResultsHeldOrNot(final UUID hearing, final boolean held) {
        final ResponseDefinitionBuilder response = okJson("""
                {"resultLines": [{"resultLineId": "%s", "offenceId": "%s", "sharedDate": "2026-12-01",
                  "delegatedPowers": {"userId": "%s"}}]}"""
                .formatted(ResultLineIds.lineId(BULK, hearing, OFFENCE, 0), OFFENCE, CLERK));
        WIREMOCK.stubFor(get(urlPathEqualTo(sharedResultsPath(hearing)))
                .willReturn(held ? response.withTransformers(HELD_READ) : response));
    }

    private static String sharedResultsPath(final UUID hearing) {
        return "/hearing-query-api/query/api/rest/hearing/hearings/" + hearing + "/2026-12-01/share-results";
    }

    private static int reads(final UUID hearing) {
        return WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(sharedResultsPath(hearing)))).size();
    }

    /** The share's success applied once: SUCCESS one version on, the slot freed, the batch counted once. */
    private static void sharedOnce(final UUID hearing, final int before) {
        assertThat(row(hearing)).containsEntry("status", "SUCCESS").containsEntry("row_version", before + 1);
        assertThat(holdsSlot(hearing)).isFalse();
        assertThat(batch()).isEqualTo("COMPLETED:1:0");
    }

    // ---------------------------------------------------------------- termination points

    @Nested
    @DisplayName("An instance stopped at each termination point, then restarted (US4 sc 6, SC-003)")
    class Termination {

        @Test
        void stopped_before_the_receipt_commits_nothing_should_be_stored_and_the_restart_should_apply_it_once()
                throws Exception {
            final UUID hearing = UUID.randomUUID();
            sentShare(hearing, 3);
            final int before = version(hearing);
            final StopAt stop = new StopAt(Point.BEFORE_RECEIPT_COMMIT);
            final Instance first = start(stop);

            final UUID eventId = publishSuccess(hearing);

            assertThat(stop.awaitStopped()).as("the instance stopped before the receipt committed").isTrue();
            first.close();
            assertThat(keptCount()).isZero();
            assertThat(version(hearing)).isEqualTo(before);
            assertThat(holdsSlot(hearing)).isTrue();
            assertThat(broker.waiting()).as("the message is redelivered").isEqualTo(1);

            start();

            await().atMost(PATIENCE).until(() -> isApplied(eventId));
            awaitAcknowledged();
            assertThat(kept(eventId)).containsEntry("reason", "CHANGED").containsEntry("failure_count", 0);
            assertThat(keptCount()).isOne();
            sharedOnce(hearing, before);
        }

        @Test
        void stopped_after_the_receipt_before_the_acknowledgement_the_duplicate_should_be_dropped_and_swept_once()
                throws Exception {
            final UUID hearing = UUID.randomUUID();
            sentSave(hearing);
            final int before = version(hearing);
            // The applier worker is held in its application until the listener stops, then stops too: nothing
            // it wrote commits, so at the stop the event is only received.
            final StopAt stop = new StopAt(Point.AFTER_RECEIPT_BEFORE_ACKNOWLEDGEMENT, Point.DURING_APPLICATION);
            final Instance first = start(stop);
            final UUID eventId = UUID.randomUUID();

            publish(eventId, SAVED, PipelineRows.saveId(hearing), hearingPayload(hearing));

            assertThat(stop.awaitStopped()).as("the instance stopped before the acknowledgement").isTrue();
            first.close();
            assertThat(kept(eventId)).as("durably received, not applied").containsEntry(STATE, RECEIVED)
                    .containsEntry("failure_count", 0);
            assertThat(version(hearing)).isEqualTo(before);
            assertThat(owner(hearing)).isEmpty();
            assertThat(broker.waiting()).as("the message is redelivered").isEqualTo(1);

            final Instance restarted = start();
            awaitAcknowledged();
            assertThat(keptCount()).as("the redelivery dropped as a duplicate").isOne();
            allDue();
            restarted.sweep();

            assertThat(keptCount()).isOne();
            assertThat(kept(eventId)).containsEntry(STATE, APPLIED).containsEntry("reason", "CHANGED")
                    .containsEntry("failure_count", 0);
            assertThat(row(hearing)).containsEntry("step", "DRAFT_SAVED").containsEntry("row_version", before + 1);
            assertThat(owner(hearing)).containsExactly(Map.of("version_written", 4, "bulk_id", BULK));
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Answer.class)
        void stopped_during_the_application_nothing_should_change_or_be_counted_and_the_restart_should_apply_it_once(
                final Answer answer) throws Exception {
            final UUID hearing = UUID.randomUUID();
            answer.seed(hearing);
            final int before = version(hearing);
            final StopAt stop = new StopAt(Point.DURING_APPLICATION);
            final Instance first = start(stop);
            final UUID eventId = UUID.randomUUID();

            answer.publish(eventId, hearing);

            assertThat(stop.awaitStopped()).as("the instance stopped during the application").isTrue();
            first.close();
            assertThat(kept(eventId)).containsEntry(STATE, RECEIVED).containsEntry("failure_count", 0);
            assertThat(version(hearing)).isEqualTo(before);
            assertThat(owner(hearing)).isEmpty();
            assertThat(batch()).isEqualTo("IN_PROGRESS:0:0");

            final Instance restarted = start();
            awaitAcknowledged();
            allDue();
            restarted.sweep();

            assertThat(kept(eventId)).containsEntry(STATE, APPLIED).containsEntry("reason", "CHANGED")
                    .containsEntry("failure_count", 0);
            assertThat(keptCount()).isOne();
            answer.appliedOnce(hearing, before);
        }

        @Test
        void stopped_after_the_shared_read_before_the_recording_the_claim_should_expire_and_the_event_apply_once()
                throws Exception {
            final UUID hearing = UUID.randomUUID();
            sentShare(hearing, 3);
            sharedResultsHeldOrNot(hearing, false);
            final int before = version(hearing);
            final StopAt stop = new StopAt(Point.AFTER_SHARED_READ);
            final Instance first = start(stop);
            final UUID eventId = UUID.randomUUID();

            publish(eventId, MANAGE, PipelineRows.shareId(hearing), state207(hearing));

            assertThat(stop.awaitStopped()).as("the instance stopped after the read").isTrue();
            first.close();
            assertThat(kept(eventId)).containsEntry(STATE, RECEIVED).containsEntry("reason", "READ_CLAIMED")
                    .containsEntry("claimed", true).containsEntry("failure_count", 0);
            assertThat(version(hearing)).isEqualTo(before);
            assertThat(holdsSlot(hearing)).isTrue();
            assertThat(reads(hearing)).isOne();

            final Instance restarted = start();
            awaitAcknowledged();
            restarted.sweep();
            assertThat(kept(eventId)).as("not taken while the claim holds").containsEntry(STATE, RECEIVED);
            allDue();
            restarted.sweep();

            assertThat(kept(eventId)).containsEntry(STATE, APPLIED).containsEntry("reason", "CHANGED")
                    .containsEntry("claimed", false).containsEntry("failure_count", 0);
            assertThat(reads(hearing)).as("one read per application").isEqualTo(2);
            sharedOnce(hearing, before);
        }

        @Test
        void stopped_just_after_the_application_commits_no_redelivery_or_sweep_should_repeat_its_effect()
                throws Exception {
            final UUID hearing = UUID.randomUUID();
            sentShare(hearing, 3);
            final int before = version(hearing);
            final StopAt stop = new StopAt(Point.AFTER_APPLICATION_COMMIT);
            final Instance first = start(stop);

            final UUID eventId = publishSuccess(hearing);

            assertThat(stop.awaitStopped()).as("the instance stopped after the commit").isTrue();
            first.close();
            assertThat(kept(eventId)).containsEntry(STATE, APPLIED);
            sharedOnce(hearing, before);

            // The message is acknowledged once handed to the applier, so a duplicate is delivered on purpose.
            final Instance restarted = start();
            awaitAcknowledged();
            publish(eventId, SUCCESS, PipelineRows.shareId(hearing), hearingPayload(hearing));
            awaitAcknowledged();
            jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now()").update();
            restarted.sweep();

            assertThat(keptCount()).isOne();
            assertThat(kept(eventId)).containsEntry(STATE, APPLIED).containsEntry("failure_count", 0);
            sharedOnce(hearing, before);
        }

        @Test
        void stopped_after_a_failed_application_before_its_count_it_should_not_be_counted_and_should_be_retried()
                throws Exception {
            final UUID hearing = UUID.randomUUID();
            sentShare(hearing, 3);
            final int before = version(hearing);
            final StopAt stop = new StopAt(Point.BEFORE_FAILURE_COUNT);
            jdbc.sql("ALTER TABLE bulk_resulting ADD CONSTRAINT synthetic_rollup_failure CHECK (done_count = 0) "
                    + "NOT VALID").update();
            final UUID eventId;
            try {
                final Instance first = start(stop);
                eventId = publishSuccess(hearing);
                assertThat(stop.awaitStopped()).as("the instance stopped before the count").isTrue();
                first.close();
            } finally {
                jdbc.sql("ALTER TABLE bulk_resulting DROP CONSTRAINT synthetic_rollup_failure").update();
            }
            assertThat(kept(eventId)).containsEntry(STATE, RECEIVED).containsEntry("failure_count", 0);
            assertThat(version(hearing)).isEqualTo(before);
            assertThat(holdsSlot(hearing)).isTrue();

            final Instance restarted = start();
            awaitAcknowledged();
            allDue();
            restarted.sweep();

            assertThat(kept(eventId)).containsEntry(STATE, APPLIED).containsEntry("failure_count", 0);
            sharedOnce(hearing, before);
        }
    }

    /** An answer whose application writes the row and slot and the batch, or the row and the ownership record. */
    enum Answer {
        /** A share success: the row, the slot and the batch. */
        SHARE_SUCCESS,
        /** A draft-saved: the row and the ownership record. */
        DRAFT_SAVED;

        void seed(final UUID hearing) {
            if (this == SHARE_SUCCESS) {
                sentShare(hearing, 3);
            } else {
                sentSave(hearing);
            }
        }

        void publish(final UUID eventId, final UUID hearing) {
            if (this == SHARE_SUCCESS) {
                OutcomeResilienceIT.publish(eventId, SUCCESS, PipelineRows.shareId(hearing), hearingPayload(hearing));
            } else {
                OutcomeResilienceIT.publish(eventId, SAVED, PipelineRows.saveId(hearing), hearingPayload(hearing));
            }
        }

        void appliedOnce(final UUID hearing, final int before) {
            if (this == SHARE_SUCCESS) {
                sharedOnce(hearing, before);
            } else {
                assertThat(row(hearing)).containsEntry("step", "DRAFT_SAVED").containsEntry("row_version", before + 1);
                assertThat(owner(hearing)).containsExactly(Map.of("version_written", 4, "bulk_id", BULK));
            }
        }
    }

    // ---------------------------------------------------------------- redelivery, dead letters, outages

    @Test
    void an_event_that_cannot_be_stored_should_be_dead_lettered_after_five_deliveries_and_a_replay_applied_once()
            throws Exception {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, 3);
        final int before = version(hearing);
        jdbc.sql("ALTER TABLE bulk_event_inbox ADD CONSTRAINT synthetic_receipt_failure CHECK (event_name <> '"
                + SUCCESS + "') NOT VALID").update();
        final UUID eventId;
        try {
            start();
            eventId = publishSuccess(hearing);
            await().atMost(PATIENCE).until(() -> broker.deadLettered() == 1);
        } finally {
            jdbc.sql("ALTER TABLE bulk_event_inbox DROP CONSTRAINT synthetic_receipt_failure").update();
        }
        assertThat(keptCount()).isZero();
        assertThat(version(hearing)).isEqualTo(before);
        assertThat(broker.waiting()).isZero();

        assertThat(broker.replayDeadLetters()).isOne();
        await().atMost(PATIENCE).until(() -> isApplied(eventId));
        awaitAcknowledged();
        publish(eventId, SUCCESS, PipelineRows.shareId(hearing), hearingPayload(hearing));
        awaitAcknowledged();

        assertThat(broker.deadLettered()).isZero();
        assertThat(keptCount()).isOne();
        assertThat(kept(eventId)).containsEntry("reason", "CHANGED").containsEntry("failure_count", 0);
        sharedOnce(hearing, before);
    }

    @Test
    void an_unreadable_message_should_be_dead_lettered_after_five_deliveries_logging_only_its_name_and_class_names() {
        final Instance instance = start();

        final List<String> lines = CapturedLogs.during(() -> {
            send(SUCCESS, "not an event " + BODY_MARKER);
            await().atMost(PATIENCE).until(() -> broker.deadLettered() == 1);
            return null;
        });

        assertThat(instance.listening()).isTrue();
        assertThat(keptCount()).isZero();
        assertThat(lines.stream().filter(line -> line.startsWith("Hearing event not taken")))
                .hasSize(EmbeddedBroker.MAX_DELIVERIES)
                .allSatisfy(line -> assertThat(line).contains("event=" + SUCCESS)
                        .contains("ListenerFailureException"));
        assertThat(lines).noneSatisfy(line -> assertThat(line).contains(BODY_MARKER));
    }

    @Test
    void the_subscriber_stopped_mid_batch_should_apply_every_answer_published_meanwhile_once_and_complete_the_batch()
            throws Exception {
        final List<UUID> hearings = IntStream.range(0, 4).mapToObj(index -> UUID.randomUUID()).toList();
        IntStream.range(0, hearings.size()).forEach(index -> sentShare(hearings.get(index), 3 + index));
        final int seeded = version(hearings.getFirst());
        final Instance first = start();
        final UUID firstEvent = publishSuccess(hearings.getFirst());
        await().atMost(PATIENCE).until(() -> isApplied(firstEvent));
        first.close();

        final List<UUID> meanwhile = hearings.subList(1, hearings.size()).stream()
                .map(OutcomeResilienceIT::publishSuccess).toList();
        assertThat(broker.waiting()).isEqualTo(meanwhile.size());
        assertThat(keptCount()).isOne();

        start();

        await().atMost(PATIENCE).until(() -> meanwhile.stream().allMatch(OutcomeResilienceIT::isApplied));
        awaitAcknowledged();
        assertThat(keptCount()).isEqualTo(hearings.size());
        assertThat(hearings).allSatisfy(hearing -> assertThat(row(hearing)).containsEntry("status", "SUCCESS")
                .containsEntry("row_version", seeded + 1));
        assertThat(batch()).isEqualTo("COMPLETED:4:0");
    }

    @Test
    void a_first_rollout_backlog_on_the_provisioned_subscription_should_drain_through_two_instances_once()
            throws Exception {
        broker.removeSubscription();
        broker.provisionSubscription();
        final List<UUID> hearings = IntStream.range(0, 4).mapToObj(index -> UUID.randomUUID()).toList();
        IntStream.range(0, hearings.size()).forEach(index -> sentShare(hearings.get(index), 3 + index));
        final int seeded = version(hearings.getFirst());
        final List<UUID> events = hearings.stream().map(OutcomeResilienceIT::publishSuccess).toList();
        assertThat(broker.waiting()).isEqualTo(events.size());

        start();
        start();

        await().atMost(PATIENCE).until(() -> events.stream().allMatch(OutcomeResilienceIT::isApplied));
        awaitAcknowledged();
        assertThat(keptCount()).isEqualTo(events.size());
        assertThat(hearings).allSatisfy(hearing -> assertThat(row(hearing)).containsEntry("row_version", seeded + 1));
        assertThat(batch()).isEqualTo("COMPLETED:4:0");
    }

    @Test
    void two_instances_should_each_take_an_event_once() throws Exception {
        final List<UUID> hearings = IntStream.range(0, 6).mapToObj(index -> UUID.randomUUID()).toList();
        IntStream.range(0, hearings.size()).forEach(index -> sentShare(hearings.get(index), 3 + index));
        final int seeded = version(hearings.getFirst());
        start();
        start();
        await().atMost(PATIENCE).until(() -> broker.consumers() == 2);

        final List<UUID> events = hearings.stream().map(OutcomeResilienceIT::publishSuccess).toList();

        await().atMost(PATIENCE).until(() -> events.stream().allMatch(OutcomeResilienceIT::isApplied));
        awaitAcknowledged();
        assertThat(keptCount()).isEqualTo(events.size());
        assertThat(events).allSatisfy(eventId -> assertThat(kept(eventId)).containsEntry("reason", "CHANGED")
                .containsEntry("failure_count", 0));
        assertThat(hearings).allSatisfy(hearing -> assertThat(row(hearing)).containsEntry("row_version", seeded + 1));
        assertThat(batch()).isEqualTo("COMPLETED:6:0");
    }

    @Test
    void the_failure_count_should_survive_a_restart_and_the_event_should_be_error_at_exactly_the_fifth_logged_once() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, 3);
        final Map<String, Object> before = row(hearing);
        final UUID eventId = UUID.randomUUID();
        final List<String> lines = new ArrayList<>();
        jdbc.sql("ALTER TABLE bulk_resulting ADD CONSTRAINT synthetic_rollup_failure CHECK (failed_count = 0) "
                + "NOT VALID").update();
        try {
            final Instance first = start();
            lines.addAll(CapturedLogs.during(() -> {
                publish(eventId, SHARE_FAILED, PipelineRows.shareId(hearing), hearingPayload(hearing));
                await().atMost(PATIENCE).until(() -> keptCount() == 1 && (Integer) kept(eventId).get("failure_count") == 1);
                IntStream.range(0, 2).forEach(run -> {
                    allDue();
                    first.sweep();
                });
                return null;
            }));
            assertThat(kept(eventId)).containsEntry("failure_count", 3);
            first.close();

            final Instance restarted = start();
            lines.addAll(CapturedLogs.during(() -> {
                allDue();
                restarted.sweep();
                assertThat(kept(eventId)).containsEntry(STATE, RECEIVED).containsEntry("failure_count", 4);
                allDue();
                restarted.sweep();
                jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now()").update();
                restarted.sweep();
                return null;
            }));
        } finally {
            jdbc.sql("ALTER TABLE bulk_resulting DROP CONSTRAINT synthetic_rollup_failure").update();
        }

        assertThat(kept(eventId)).containsEntry(STATE, "ERROR").containsEntry("reason", "FAILED_REPEATEDLY")
                .containsEntry("failure_count", 5);
        assertThat(lines.stream().filter(line -> line.startsWith("Kept event in ERROR"))).hasSize(1);
        assertThat(row(hearing)).isEqualTo(before);
        assertThat(holdsSlot(hearing)).isTrue();
        assertThat(batch()).isEqualTo("IN_PROGRESS:0:0");
    }

    // ---------------------------------------------------------------- the STATE "207" read claim and the sweep

    @Test
    void the_shared_read_claim_with_two_instances_should_make_one_read_and_apply_the_event_once() throws Exception {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, 3);
        sharedResultsHeldOrNot(hearing, true);
        final int before = version(hearing);
        final Instance first = start();
        final Instance second = start();
        final UUID eventId = UUID.randomUUID();
        final KeptEventKey key = new KeptEventKey(eventId, MANAGE);

        publish(eventId, MANAGE, PipelineRows.shareId(hearing), state207(hearing));
        assertThat(HELD.started.await(PATIENCE.toSeconds(), TimeUnit.SECONDS)).as("the read is under way").isTrue();
        assertThat(kept(eventId)).containsEntry(STATE, RECEIVED).containsEntry("reason", "READ_CLAIMED")
                .containsEntry("claimed", true);
        final CompletableFuture<Void> others = CompletableFuture.runAsync(() -> {
            first.applier().apply(key);
            second.applier().apply(key);
            first.sweep();
            second.sweep();
        });
        others.get(PATIENCE.toSeconds(), TimeUnit.SECONDS);
        assertThat(kept(eventId)).as("held by the claim meanwhile").containsEntry(STATE, RECEIVED)
                .containsEntry("failure_count", 0);
        HELD.released.countDown();

        await().atMost(PATIENCE).until(() -> isApplied(eventId));
        awaitAcknowledged();
        assertThat(reads(hearing)).isOne();
        assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(".*")))).as("no hearing command").isEmpty();
        assertThat(kept(eventId)).containsEntry("reason", "CHANGED").containsEntry("failure_count", 0);
        sharedOnce(hearing, before);
    }

    @Test
    void the_sweep_should_take_an_applicable_event_in_the_next_run_behind_more_than_one_runs_worth_of_waiting_ones() {
        final Instance instance = start();
        final List<UUID> waitingRows = IntStream.range(0, 4).mapToObj(index -> UUID.randomUUID()).toList();
        final UUID applicableRow = UUID.randomUUID();
        IntStream.range(0, waitingRows.size() + 1).forEach(index -> PipelineRows.row(jdbc,
                index < waitingRows.size() ? waitingRows.get(index) : applicableRow, IN_PROGRESS, "ATTENDANCE_SENT",
                "pending_defendant_id = '" + D1 + "', next_attempt_at = now() + interval '1 minute'"));
        final List<UUID> waiting = waitingRows.stream().map(hearing -> {
            final UUID eventId = UUID.randomUUID();
            publish(eventId, "public.hearing.defendant-attendance-updated", PipelineRows.attendanceId(hearing, D2),
                    ", \"hearingId\": \"%s\", \"defendantId\": \"%s\", \"attendanceDay\": {\"day\": \"2026-12-01\"}"
                            .formatted(hearing, D2));
            return eventId;
        }).toList();
        final UUID applicable = publishSuccess(applicableRow);
        await().atMost(PATIENCE).until(() -> keptCount() == waiting.size() + 1 && waiting.stream()
                .allMatch(eventId -> "AWAITING_COMMAND".equals(kept(eventId).get("reason"))));
        assertThat(kept(applicable)).containsEntry(STATE, RECEIVED).containsEntry("reason", "AWAITING_COMMAND");
        IntStream.range(0, waiting.size()).forEach(index -> jdbc.sql(
                        "UPDATE bulk_event_inbox SET next_apply_at = now() - make_interval(mins => :m) WHERE event_id = :e")
                .param("m", 10 - index).param("e", waiting.get(index)).update());
        final String share = PipelineRows.shareId(applicableRow);
        jdbc.sql("""
                        UPDATE bulk_resulting_hearing SET step = 'SHARE_SENT', command_correlation_id = :s,
                               share_correlation_ids = ARRAY[:s], pending_defendant_id = NULL,
                               confirmed_defendant_ids = CAST(:confirmed AS uuid[])
                         WHERE hearing_id = :h""")
                .param("s", share).param("confirmed", "{" + D1 + "," + D2 + "}").param("h", applicableRow).update();
        jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now() - interval '1 minute' WHERE event_id = :e")
                .param("e", applicable).update();

        instance.sweep();
        assertThat(kept(applicable)).as("behind a whole run of waiting events").containsEntry(STATE, RECEIVED);
        instance.sweep();

        assertThat(kept(applicable)).containsEntry(STATE, APPLIED).containsEntry("reason", "CHANGED");
        assertThat(row(applicableRow)).containsEntry("status", "SUCCESS");
        assertThat(waiting).allSatisfy(eventId -> assertThat(kept(eventId)).containsEntry(STATE, RECEIVED)
                .containsEntry("reason", "AWAITING_COMMAND").containsEntry("failure_count", 0));
    }
}

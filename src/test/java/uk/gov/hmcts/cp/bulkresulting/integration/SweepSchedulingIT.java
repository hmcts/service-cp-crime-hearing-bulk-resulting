package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D1;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PollGate;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * The outcome events' sweep and 004's pipeline poller are scheduled apart: a sweep held in a STATE
 * "207" read (hearing answering slowly) does not hold back the poller, which keeps polling on Boot's
 * scheduler while the read is open. The poller's readiness gate is replaced by one that counts the
 * polls and lets none through. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.events.enabled=true", "spring.artemis.mode=embedded",
    "bulkresulting.events.sweep-interval=200ms", "bulkresulting.pipeline.poll-interval=100ms",
    "bulkresulting.pipeline.read-timeout=10s"})
class SweepSchedulingIT {

    private static final String MANAGE = "public.hearing.manage-results-failed";
    private static final Duration HELD_READ = Duration.ofSeconds(6);
    private static final CountingPollGate POLLS = new CountingPollGate();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions());

    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private ApplicationContext context;

    @BeforeAll
    static void startWireMock() {
        WIREMOCK.start();
    }

    @AfterAll
    static void stopWireMock() {
        WIREMOCK.stop();
    }

    @DynamicPropertySource
    static void cpBaseUrl(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> baseUrl(WIREMOCK));
    }

    private Map<String, Object> kept(final UUID eventId) {
        return jdbc.sql("SELECT state, reason, read_claim_token IS NOT NULL AS claimed FROM bulk_event_inbox "
                + "WHERE event_id = :e").param("e", eventId).query().singleRow();
    }

    @Test
    void a_sweep_held_in_its_207_read_should_not_hold_back_the_pipeline_poller() {
        PipelineRows.clear(jdbc);
        PipelineRows.batch(jdbc, "NOT_PRESENT");
        final UUID hearing = UUID.randomUUID();
        final String share = PipelineRows.shareId(hearing);
        PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "SHARE_SENT", "command_correlation_id = '" + share
                + "', share_correlation_ids = ARRAY['" + share + "'], confirmed_defendant_ids = '{" + D1 + "}', "
                + "read_targets = CAST('[{\"caseId\": \"c0000000-0000-4000-8000-000000000001\", \"defendants\": "
                + "[{\"defendantId\": \"" + D1 + "\", \"offenceIds\": [\"f0000000-0000-4000-8000-000000000001\"]}]}]' "
                + "AS jsonb), version_read = 3, next_attempt_at = now() + interval '1 minute'");
        WIREMOCK.stubFor(get(urlPathEqualTo("/hearing-query-api/query/api/rest/hearing/hearings/" + hearing
                + "/2026-12-01/share-results")).willReturn(okJson("{\"resultLines\": []}")
                .withFixedDelay((int) HELD_READ.toMillis())));
        final UUID eventId = UUID.randomUUID();
        // Kept straight into the store, as a receipt the workers refused: only the sweep applies it.
        jdbc.sql("""
                        INSERT INTO bulk_event_inbox (event_id, event_name, correlation_id, bulk_id, hearing_id,
                                                      hearing_day, attempt, step, error_type, error_code)
                        VALUES (:e, :n, :c, :b, :h, DATE '2026-12-01', 1, 'share', 'STATE', '207')""")
                .param("e", eventId).param("n", MANAGE).param("c", share).param("b", BULK).param("h", hearing)
                .update();

        await().atMost(Duration.ofSeconds(5)).until(() -> Boolean.TRUE.equals(kept(eventId).get("claimed")));
        final int pollsAtTheRead = POLLS.polls.get();

        await().atMost(Duration.ofSeconds(4)).until(() -> POLLS.polls.get() >= pollsAtTheRead + 3);

        assertThat(kept(eventId)).as("the sweep's read is still open").containsEntry("state", "RECEIVED")
                .containsEntry("reason", "READ_CLAIMED").containsEntry("claimed", true);
        assertThat(POLLS.threads).as("the poller on Boot's scheduler, never the sweep's")
                .noneMatch(name -> name.startsWith("outcome-sweep-"));
        assertThat(context.containsBean("taskScheduler")).as("Boot's scheduler, unchanged for the poller").isTrue();
        await().atMost(HELD_READ.plusSeconds(10)).until(() -> "APPLIED".equals(kept(eventId).get("state")));
    }

    /** Supplies the counting readiness gate. */
    @TestConfiguration
    static class CountingPollGateConfiguration {

        @Bean
        PollGate pollGate() {
            return POLLS;
        }
    }

    /** Counts each poll and the thread it ran on, and lets none through. */
    private static final class CountingPollGate implements PollGate {

        private final AtomicInteger polls = new AtomicInteger();
        private final Set<String> threads = ConcurrentHashMap.newKeySet();

        @Override
        public boolean open() {
            threads.add(Thread.currentThread().getName());
            polls.incrementAndGet();
            return false;
        }
    }
}

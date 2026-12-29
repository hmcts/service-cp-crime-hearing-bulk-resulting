package uk.gov.hmcts.cp.bulkresulting.cp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallAttempt;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * 004's query transport's own line and call hook (004 plan.md, cp): a failed call writes one WARN line
 * and records its attempt, a used answer records its attempt only, and a call whose thread is interrupted
 * when it fails (a read abandoned as its caller stops) writes no line and records no attempt, its result
 * and its interrupt kept. Against WireMock; every fixture is synthetic.
 */
@DisplayName("004's query transport: its failure line and call hook")
class PipelineQueryHttpTest {

    private static final String PATH = "/synthetic-query-api/query/api/rest/synthetic/items";
    private static final String TYPE = "application/vnd.synthetic.get-item+json";
    private static final String OPERATION = "synthetic.get-item";
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777b01");
    private static final String FAILED_LINE = "Dependency synthetic query failed";
    private static final Duration PATIENCE = Duration.ofSeconds(10);
    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());

    private CallObserver observer;
    private PipelineQueryHttp http;

    @BeforeAll
    static void start() {
        WIREMOCK.start();
    }

    @AfterAll
    static void stop() {
        WIREMOCK.stop();
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
        observer = mock(CallObserver.class);
        http = new PipelineQueryHttp(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2), Duration.ofSeconds(5),
                "synthetic", "read", observer);
    }

    private QueryResult<JsonNode> call() {
        final URI uri = http.uri(PATH);
        return http.get(OPERATION, uri, TYPE, SUBMITTER, node -> node);
    }

    private static List<ILoggingEvent> transportLines(final Runnable calls) {
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            calls.run();
            return capture.quietEvents().stream()
                    .filter(event -> event.getLoggerName().equals(PipelineQueryHttp.class.getName()))
                    .toList();
        }
    }

    private CallAttempt attempt() {
        final ArgumentCaptor<CallAttempt> attempt = ArgumentCaptor.forClass(CallAttempt.class);
        verify(observer).attemptEnded(attempt.capture());
        return attempt.getValue();
    }

    @Test
    @DisplayName("A call interrupted while it waits for its answer writes no line and records no attempt")
    void a_call_interrupted_in_flight_should_write_no_line_and_record_no_attempt() {
        WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson("{}").withFixedDelay(3_000)));
        final AtomicReference<QueryResult<JsonNode>> result = new AtomicReference<>();
        final AtomicBoolean stillInterrupted = new AtomicBoolean();

        final List<ILoggingEvent> lines = transportLines(() -> {
            final Thread caller = Thread.ofPlatform().name("synthetic-read").start(() -> {
                try {
                    result.set(call());
                } finally {
                    stillInterrupted.set(Thread.currentThread().isInterrupted());
                }
            });
            await().atMost(PATIENCE).until(() -> !WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(PATH))).isEmpty());
            caller.interrupt();
            await().atMost(PATIENCE).until(() -> !caller.isAlive());
        });

        assertThat(result.get()).as("the result, classified as before")
                .isEqualTo(new QueryResult.Unavailable<>("failure=reset"));
        assertThat(stillInterrupted).as("the interrupt kept").isTrue();
        assertThat(lines).as("no failure line for a call interrupted as its caller stops").isEmpty();
        verifyNoInteractions(observer);
    }

    @Test
    @DisplayName("A call made with its thread already interrupted writes no line and records no attempt")
    void a_call_on_an_interrupted_thread_should_write_no_line_and_record_no_attempt() {
        WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson("{}").withFixedDelay(2_000)));
        final AtomicReference<QueryResult<JsonNode>> result = new AtomicReference<>();
        final AtomicBoolean stillInterrupted = new AtomicBoolean();

        final List<ILoggingEvent> lines = transportLines(() -> {
            Thread.currentThread().interrupt();
            try {
                result.set(call());
            } finally {
                stillInterrupted.set(Thread.interrupted());
            }
        });

        assertThat(result.get()).as("the result, a failure as before").isInstanceOf(QueryResult.Unavailable.class);
        assertThat(stillInterrupted).as("the interrupt kept").isTrue();
        assertThat(lines).as("no failure line for a call on an interrupted thread").isEmpty();
        verifyNoInteractions(observer);
    }

    @Test
    @DisplayName("A used answer whose thread is interrupted as it is read still records its attempt")
    void a_used_answer_on_an_interrupted_thread_should_record_its_attempt_and_write_no_line() {
        WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson("{\"id\": 1}")));
        final AtomicReference<QueryResult<JsonNode>> result = new AtomicReference<>();
        final AtomicBoolean stillInterrupted = new AtomicBoolean();

        final List<ILoggingEvent> lines = transportLines(() -> {
            try {
                result.set(http.get(OPERATION, http.uri(PATH), TYPE, SUBMITTER, node -> {
                    Thread.currentThread().interrupt();
                    return node;
                }));
            } finally {
                stillInterrupted.set(Thread.interrupted());
            }
        });

        assertThat(result.get()).as("the answer, used").isInstanceOf(QueryResult.Ok.class);
        assertThat(stillInterrupted).as("the interrupt kept").isTrue();
        assertThat(lines).as("no line for a used answer").isEmpty();
        assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").as("its attempt, recorded")
                .isEqualTo(new CallAttempt("synthetic", OPERATION, "pipeline", "read", CallAttempt.Outcome.SUCCESS,
                        200, null, Duration.ZERO, 1, true));
    }

    @Test
    @DisplayName("An answered failure whose thread is interrupted as it is read writes no line and records no attempt")
    void an_answered_failure_on_an_interrupted_thread_should_write_no_line_and_record_no_attempt() {
        WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson("{\"id\": 1}")));
        final AtomicReference<QueryResult<JsonNode>> result = new AtomicReference<>();
        final AtomicBoolean stillInterrupted = new AtomicBoolean();

        final List<ILoggingEvent> lines = transportLines(() -> {
            try {
                result.set(http.get(OPERATION, http.uri(PATH), TYPE, SUBMITTER, node -> {
                    Thread.currentThread().interrupt();
                    throw new UnreadableAnswerException();
                }));
            } finally {
                stillInterrupted.set(Thread.interrupted());
            }
        });

        assertThat(result.get()).as("the result, classified as before").isEqualTo(new QueryResult.Unreadable<>());
        assertThat(stillInterrupted).as("the interrupt kept").isTrue();
        assertThat(lines).as("no failure line for a failed call on an interrupted thread, answered or not")
                .isEmpty();
        verifyNoInteractions(observer);
    }

    @Test
    void an_uninterrupted_failed_status_should_write_one_line_and_record_its_attempt() {
        WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(503)));

        final List<ILoggingEvent> lines = transportLines(this::call);

        assertThat(lines).as("one failure line").hasSize(1);
        assertThat(lines.getFirst().getLevel()).isEqualTo(Level.WARN);
        assertThat(lines.getFirst().getFormattedMessage()).startsWith(FAILED_LINE);
        assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                "synthetic", OPERATION, "pipeline", "read", CallAttempt.Outcome.FAILED, 503, null, Duration.ZERO, 1,
                true));
    }

    @Test
    void an_uninterrupted_transport_failure_should_write_one_line_and_record_its_attempt() {
        WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        final AtomicReference<QueryResult<JsonNode>> result = new AtomicReference<>();

        final List<ILoggingEvent> lines = transportLines(() -> result.set(call()));

        assertThat(result.get()).isEqualTo(new QueryResult.Unavailable<>("failure=reset"));
        assertThat(lines).as("one failure line").hasSize(1);
        assertThat(lines.getFirst().getFormattedMessage()).startsWith(FAILED_LINE);
        assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                "synthetic", OPERATION, "pipeline", "read", CallAttempt.Outcome.NO_ANSWER, null, "reset",
                Duration.ZERO, 1, true));
    }

    @Test
    void a_used_answer_should_record_its_attempt_and_write_no_line() {
        WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson("{\"id\": 1}")));

        final List<ILoggingEvent> lines = transportLines(this::call);

        assertThat(lines).isEmpty();
        verify(observer, times(1)).attemptEnded(any());
        assertThat(attempt().outcome()).isEqualTo(CallAttempt.Outcome.SUCCESS);
    }
}

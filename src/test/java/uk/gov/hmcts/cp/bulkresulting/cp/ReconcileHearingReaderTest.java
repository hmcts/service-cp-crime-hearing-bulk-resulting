package uk.gov.hmcts.cp.bulkresulting.cp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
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
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.Park;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReadOutcome;
import uk.gov.hmcts.cp.bulkresulting.reconcile.UnconfirmedRow;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * Reconcile's reads of hearing's record, as the batch's submitter, against WireMock (006 FR-011,
 * FR-012; US2 scenario 6; contracts/consumed-apis.md): the exact paths with the batch's hearing date
 * and media types, {@code CJSCPPUID} = the stored submitter and no correlation id, one attempt, its own
 * timeouts; the raw share lines and the draft's classification returned unjudged; 401 and 403 refused;
 * everything else that is not a readable 2xx a failed read, with exactly one 006 line each that holds
 * no body and no user id. Every fixture is synthetic.
 */
@DisplayName("Reconcile's hearing reads (FR-011, FR-012)")
class ReconcileHearingReaderTest {

    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000701");
    private static final UUID BATCH_REF = UUID.fromString("c0000000-0000-4000-8000-000000000701");
    private static final UUID HEARING = UUID.fromString("a0000000-0000-4000-8000-000000000701");
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777701");
    private static final UUID SHARER = UUID.fromString("99999999-9999-4999-8999-999999999701");
    private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000701");
    private static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000702");
    private static final UUID L1 = UUID.fromString("10000000-0000-4000-8000-000000000701");
    private static final UUID L2 = UUID.fromString("10000000-0000-4000-8000-000000000702");
    private static final LocalDate DAY = LocalDate.parse("2026-11-27");
    private static final String QUERY = "/hearing-query-api/query/api/rest/hearing/hearings/" + HEARING + "/2026-11-27";
    private static final String SHARE_PATH = QUERY + "/share-results";
    private static final String DRAFT_PATH = QUERY + "/draft-result";
    private static final String SHARE_TYPE = "application/vnd.hearing.get-share-result-v2+json";
    private static final String DRAFT_TYPE = "application/vnd.hearing.get-draft-result-v2+json";
    private static final String BODY_MARKER = "synthetic-body-marker";
    private static final String READ_FAILED = "hearing read failed";
    private static final Duration PATIENCE = Duration.ofSeconds(10);
    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());

    private ReconcileHearingReader reader;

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
        reader = readerAt(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(5));
    }

    private static ReconcileHearingReader readerAt(final String baseUrl, final Duration readTimeout) {
        return new ReconcileHearingReader(baseUrl, Duration.ofSeconds(2), readTimeout, new NoOpCallObserver());
    }

    private static UnconfirmedRow row(final UUID batchRef) {
        final Instant then = Instant.parse("2026-11-27T10:00:00Z");
        return new UnconfirmedRow(BULK, batchRef, HEARING, 4, Step.SHARE_SENT, 1, 2, Set.of(O1, O2),
                List.of(), true, "synthetic-share", Park.NONE, null, null, then, then, SUBMITTER, DAY, 1, false,
                true, false, false);
    }

    private static void answer(final String path, final String body) {
        WIREMOCK.stubFor(get(urlPathEqualTo(path)).willReturn(okJson(body)));
    }

    private static void status(final String path, final int status) {
        WIREMOCK.stubFor(get(urlPathEqualTo(path)).willReturn(aResponse().withStatus(status).withBody(BODY_MARKER)));
    }

    private static String line(final UUID lineId, final UUID offenceId, final String sharedDate) {
        return """
                {"resultLineId": "%s", "offenceId": "%s"%s, "delegatedPowers": {"userId": "%s"}}"""
                .formatted(lineId, offenceId, sharedDate == null ? "" : ", \"sharedDate\": \"" + sharedDate + "\"",
                        SHARER);
    }

    @Nested
    @DisplayName("get-share-result-v2")
    class Share {

        @Test
        void share_should_be_read_once_as_the_submitter_for_the_batchs_hearing_date() {
            answer(SHARE_PATH, "{\"resultLines\": []}");

            reader.readShare(row(null));

            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(SHARE_PATH))
                    .withHeader("Accept", equalTo(SHARE_TYPE))
                    .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", absent()));
            assertThat(WIREMOCK.getAllServeEvents()).hasSize(1);
        }

        @Test
        void share_lines_should_be_returned_raw_in_hearings_order() {
            answer(SHARE_PATH, "{\"resultLines\": [%s, %s]}".formatted(line(L1, O1, "2026-11-27"),
                    line(L2, O2, null)));

            assertThat(reader.readShare(row(null))).isEqualTo(new ReadOutcome.ShareLines(List.of(
                    new ShareLine(L1, O1, DAY, SHARER), new ShareLine(L2, O2, null, SHARER))));
        }

        @Test
        void an_empty_result_lines_should_be_no_lines() {
            answer(SHARE_PATH, "{\"resultLines\": []}");

            assertThat(reader.readShare(row(null))).isEqualTo(new ReadOutcome.ShareLines(List.of()));
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "not json", "{}", "{\"resultLines\": null}", "{\"resultLines\": {}}",
            "{\"resultLines\": [{\"resultLineId\": \"not-a-uuid\", \"offenceId\": \"f0000000-0000-4000-8000-000000000701\"}]}",
            "{\"resultLines\": [{\"resultLineId\": \"10000000-0000-4000-8000-000000000701\","
                + " \"offenceId\": \"f0000000-0000-4000-8000-000000000701\", \"sharedDate\": \"yesterday\"}]}",
            "{\"resultLines\": [{\"resultLineId\": \"10000000-0000-4000-8000-000000000701\","
                + " \"offenceId\": \"f0000000-0000-4000-8000-000000000701\", \"sharedDate\": \"2026-11-27garbage\"}]}",
            "{\"resultLines\": [{\"resultLineId\": \"10000000-0000-4000-8000-000000000701\","
                + " \"offenceId\": \"f0000000-0000-4000-8000-000000000701\", \"sharedDate\": \"2026-11-27T09:00:00Z\"}]}",
            "{\"resultLines\": [{\"resultLineId\": \"10000000-0000-4000-8000-000000000701\","
                + " \"offenceId\": \"f0000000-0000-4000-8000-000000000701\", \"sharedDate\": \"2026-02-30\"}]}",
            "{\"resultLines\": [{\"resultLineId\": \"10000000-0000-4000-8000-000000000701\"}]}",
            "{\"resultLines\": [{\"resultLineId\": \"10000000-0000-4000-8000-000000000701\", \"offenceId\": \"o1\"}]}"
        })
        void a_share_answer_breaking_the_rules_should_be_a_failed_read(final String body) {
            WIREMOCK.stubFor(get(urlPathEqualTo(SHARE_PATH)).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", SHARE_TYPE).withBody(body)));

            assertThat(reader.readShare(row(null))).isEqualTo(new ReadOutcome.Failed("failure=unreadable"));
        }
    }

    @Nested
    @DisplayName("get-draft-result-v2")
    class Draft {

        @Test
        void draft_should_be_read_once_as_the_submitter_for_the_batchs_hearing_date() {
            answer(DRAFT_PATH, "{\"targets\": []}");

            reader.readDraft(row(null));

            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(DRAFT_PATH))
                    .withHeader("Accept", equalTo(DRAFT_TYPE))
                    .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", absent()));
            assertThat(WIREMOCK.getAllServeEvents()).hasSize(1);
        }

        @Test
        void a_versioned_draft_should_be_its_version() {
            answer(DRAFT_PATH, "{\"version\": 3, \"resultLines\": {\"%s\": {}}}".formatted(L1));

            assertThat(reader.readDraft(row(null))).isEqualTo(new ReadOutcome.DraftAnswer(new HearingDraft.Versioned(3)));
        }

        @Test
        void the_uis_compressed_draft_should_be_another_writers_never_a_failed_read() {
            answer(DRAFT_PATH, "{\"body\": \"H4sIAAAAAAAA\", \"__metadata__\": {\"version\": 1}}");

            assertThat(reader.readDraft(row(null))).isEqualTo(new ReadOutcome.DraftAnswer(new HearingDraft.NotBulks()));
        }

        @Test
        void the_targets_answer_should_be_no_draft_at_version_zero() {
            answer(DRAFT_PATH, "{\"targets\": [{\"offenceId\": \"%s\"}]}".formatted(O1));

            assertThat(reader.readDraft(row(null))).isEqualTo(new ReadOutcome.DraftAnswer(new HearingDraft.None(0)));
        }

        @Test
        void an_empty_draft_should_be_no_draft_at_its_version() {
            answer(DRAFT_PATH, "{\"version\": 4, \"resultLines\": {}}");

            assertThat(reader.readDraft(row(null))).isEqualTo(new ReadOutcome.DraftAnswer(new HearingDraft.None(4)));
        }

        @ParameterizedTest
        @ValueSource(strings = {"not json", "{}", "{\"version\": \"three\"}", "[]"})
        void an_unreadable_draft_should_be_a_failed_read(final String body) {
            WIREMOCK.stubFor(get(urlPathEqualTo(DRAFT_PATH)).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", DRAFT_TYPE).withBody(body)));

            assertThat(reader.readDraft(row(null))).isEqualTo(new ReadOutcome.Failed("failure=unreadable"));
        }
    }

    @Nested
    @DisplayName("Read outcomes: refused, failed, one attempt")
    class Outcomes {

        @ParameterizedTest
        @ValueSource(ints = {401, 403})
        void a_refusal_of_either_read_should_be_refused(final int status) {
            status(SHARE_PATH, status);
            status(DRAFT_PATH, status);

            assertThat(reader.readShare(row(null))).isEqualTo(new ReadOutcome.Refused(status));
            assertThat(reader.readDraft(row(null))).isEqualTo(new ReadOutcome.Refused(status));
        }

        @ParameterizedTest
        @ValueSource(ints = {408, 429, 500, 502, 503, 504, 302, 400, 404, 409})
        void any_other_status_should_be_a_failed_read_after_one_attempt(final int status) {
            status(SHARE_PATH, status);
            status(DRAFT_PATH, status);

            assertThat(reader.readShare(row(null))).isEqualTo(new ReadOutcome.Failed("status=" + status));
            assertThat(reader.readDraft(row(null))).isEqualTo(new ReadOutcome.Failed("status=" + status));
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(SHARE_PATH)));
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(DRAFT_PATH)));
        }

        @Test
        void a_reset_connection_should_be_a_failed_read() {
            WIREMOCK.stubFor(get(urlPathEqualTo(SHARE_PATH)).willReturn(aResponse()
                    .withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertThat(reader.readShare(row(null))).isEqualTo(new ReadOutcome.Failed("failure=reset"));
        }

        @Test
        void a_refused_connection_should_be_a_failed_read() throws IOException {
            final int port;
            try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                port = socket.getLocalPort();
            }

            assertThat(readerAt(Loopback.baseUrl(port), Duration.ofSeconds(5)).readShare(row(null)))
                    .isEqualTo(new ReadOutcome.Failed("failure=connection-refused"));
        }

        @Test
        void an_answer_slower_than_reconciles_read_timeout_should_be_a_failed_read() {
            WIREMOCK.stubFor(get(urlPathEqualTo(SHARE_PATH)).willReturn(okJson("{\"resultLines\": []}")
                    .withFixedDelay(2_000)));

            assertThat(readerAt(Loopback.baseUrl(WIREMOCK), Duration.ofMillis(500)).readShare(row(null)))
                    .isEqualTo(new ReadOutcome.Failed("failure=timeout"));
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(SHARE_PATH)));
        }
    }

    @Nested
    @DisplayName("006's read-failure line")
    class Logging {

        private List<ILoggingEvent> readFailedLines(final Runnable reads) {
            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                reads.run();
                return capture.quietEvents().stream()
                        .filter(event -> event.getLoggerName().equals(ReconcileHearingReader.class.getName()))
                        .toList();
            }
        }

        @Test
        void each_failed_or_refused_read_should_write_exactly_one_line_with_its_fields() {
            status(SHARE_PATH, 503);
            status(DRAFT_PATH, 403);

            final List<ILoggingEvent> lines = readFailedLines(() -> {
                reader.readShare(row(null));
                reader.readDraft(row(null));
            });

            assertThat(lines).as("one 006 line per failed or refused read").hasSize(2);
            assertThat(lines).allSatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).startsWith(READ_FAILED);
                assertThat(event.getMDCPropertyMap()).containsEntry("bulkId", BULK.toString())
                        .containsEntry("hearingId", HEARING.toString()).doesNotContainKey("batchRef")
                        .containsKey("elapsedMs");
            });
            assertThat(lines.stream().map(event -> event.getMDCPropertyMap().get("operation")).toList())
                    .containsExactly("hearing.get-share-result-v2", "hearing.get-draft-result-v2");
            assertThat(lines.stream().map(event -> event.getMDCPropertyMap().get("failure")).toList())
                    .containsExactly("status=503", "status=403");
        }

        @Test
        void a_batch_with_a_batch_ref_should_be_named_by_it_never_by_its_bulk_id() {
            status(SHARE_PATH, 500);

            final List<ILoggingEvent> lines = readFailedLines(() -> reader.readShare(row(BATCH_REF)));

            assertThat(lines).hasSize(1);
            assertThat(lines.getFirst().getMDCPropertyMap()).containsEntry("batchRef", BATCH_REF.toString())
                    .doesNotContainKey("bulkId");
            assertThat(lines.getFirst().getFormattedMessage()).doesNotContain(BULK.toString());
        }

        @Test
        void no_line_should_hold_a_body_or_a_user_id() {
            status(SHARE_PATH, 500);
            answer(DRAFT_PATH, "{\"version\": \"" + BODY_MARKER + "\"}");

            final List<ILoggingEvent> lines = readFailedLines(() -> {
                reader.readShare(row(null));
                reader.readDraft(row(null));
            });

            assertThat(lines).hasSize(2);
            assertThat(lines).allSatisfy(event -> {
                final String all = event.getFormattedMessage() + event.getMDCPropertyMap();
                assertThat(all).doesNotContain(BODY_MARKER, SUBMITTER.toString(), SHARER.toString());
            });
        }

        @Test
        @DisplayName("A read interrupted as the run ends writes no line; a real failure still writes one")
        void a_read_interrupted_at_run_end_should_write_no_line() {
            WIREMOCK.stubFor(get(urlPathEqualTo(SHARE_PATH)).willReturn(okJson("{\"resultLines\": []}")
                    .withFixedDelay(2_000)));
            final AtomicReference<ReadOutcome> interrupted = new AtomicReference<>();
            final AtomicBoolean stillInterrupted = new AtomicBoolean();

            final List<ILoggingEvent> quiet = readFailedLines(() -> {
                Thread.currentThread().interrupt();
                try {
                    interrupted.set(reader.readShare(row(null)));
                } finally {
                    stillInterrupted.set(Thread.interrupted());
                }
            });
            WIREMOCK.resetAll();
            status(SHARE_PATH, 503);
            final List<ILoggingEvent> real = readFailedLines(() -> reader.readShare(row(null)));

            assertThat(interrupted.get()).as("the interrupted read").isInstanceOf(ReadOutcome.Failed.class);
            assertThat(stillInterrupted).as("the interrupt kept").isTrue();
            assertThat(quiet).as("no 006 line for a read interrupted at run end").isEmpty();
            assertThat(real).as("one 006 line for a real failure").hasSize(1);
        }

        @Test
        @DisplayName("A read abandoned as a run ends records no attempt and writes no 004 line; a real failure does")
        void a_read_abandoned_at_run_end_should_record_no_attempt_and_write_no_004_line() {
            WIREMOCK.stubFor(get(urlPathEqualTo(SHARE_PATH)).willReturn(okJson("{\"resultLines\": []}")
                    .withFixedDelay(3_000)));
            final CallObserver observer = mock(CallObserver.class);
            final ReconcileHearingReader observed = new ReconcileHearingReader(Loopback.baseUrl(WIREMOCK),
                    Duration.ofSeconds(2), Duration.ofSeconds(5), observer);
            final AtomicReference<ReadOutcome> abandoned = new AtomicReference<>();

            final List<ILoggingEvent> quiet;
            try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
                quiet = transportAndReadLines(() -> {
                    pool.execute(() -> abandoned.set(observed.readShare(row(null))));
                    await().atMost(PATIENCE)
                            .until(() -> !WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(SHARE_PATH))).isEmpty());
                    // As the run's read pool ends: the read still waiting for hearing is interrupted.
                    pool.shutdownNow();
                    await().atMost(PATIENCE).until(pool::isTerminated);
                });
            }

            assertThat(abandoned.get()).as("the abandoned read").isInstanceOf(ReadOutcome.Failed.class);
            assertThat(quiet).as("no 004 or 006 line for a read abandoned as the run ends").isEmpty();
            verifyNoInteractions(observer);

            WIREMOCK.resetAll();
            status(SHARE_PATH, 503);
            final List<ILoggingEvent> real = transportAndReadLines(() -> observed.readShare(row(null)));

            assertThat(real.stream().map(ILoggingEvent::getLoggerName).toList()).as("one line of each for a real failure")
                    .containsExactlyInAnyOrder(PipelineQueryHttp.class.getName(), ReconcileHearingReader.class.getName());
            verify(observer, times(1)).attemptEnded(any());
        }

        private List<ILoggingEvent> transportAndReadLines(final Runnable reads) {
            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                reads.run();
                return capture.quietEvents().stream()
                        .filter(event -> event.getLoggerName().equals(ReconcileHearingReader.class.getName())
                                || event.getLoggerName().equals(PipelineQueryHttp.class.getName()))
                        .toList();
            }
        }

        @Test
        void a_read_that_answers_should_write_no_006_line() {
            answer(SHARE_PATH, "{\"resultLines\": []}");

            assertThat(readFailedLines(() -> reader.readShare(row(null)))).isEmpty();
        }
    }

    @Nested
    @DisplayName("Test-only pause point")
    class Pause {

        @Test
        void the_pause_point_should_be_reached_after_each_read_and_before_its_outcome() {
            answer(SHARE_PATH, "{\"resultLines\": []}");
            answer(DRAFT_PATH, "{\"targets\": []}");
            final List<Map.Entry<ReconcileHearingReader.PausePoint, Integer>> reached = new ArrayList<>();
            final ReconcileHearingReader pausing = new ReconcileHearingReader(Loopback.baseUrl(WIREMOCK),
                    Duration.ofSeconds(2), Duration.ofSeconds(5), new NoOpCallObserver()) {
                @Override
                protected void pauseAt(final PausePoint point) {
                    reached.add(Map.entry(point, WIREMOCK.getAllServeEvents().size()));
                }
            };

            pausing.readShare(row(null));
            pausing.readDraft(row(null));

            assertThat(reached).as("pause points reached, with the requests made by then").containsExactly(
                    Map.entry(ReconcileHearingReader.PausePoint.AFTER_READ, 1),
                    Map.entry(ReconcileHearingReader.PausePoint.AFTER_READ, 2));
        }
    }
}

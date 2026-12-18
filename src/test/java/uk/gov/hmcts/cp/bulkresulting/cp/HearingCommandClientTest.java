package uk.gov.hmcts.cp.bulkresulting.cp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import uk.gov.hmcts.cp.bulkresulting.pipeline.AttendanceCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CallResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CourtClerk;
import uk.gov.hmcts.cp.bulkresulting.pipeline.DraftBuilder;
import uk.gov.hmcts.cp.bulkresulting.pipeline.HearingRowRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultDefinition;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SaveCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SendWindow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLineBuilder;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallAttempt;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

class HearingCommandClientTest {

    private static final String PATH = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());
    private static final AttendanceCommand COMMAND = new AttendanceCommand(PipelineFixtures.SUBMITTER, "corr",
            PipelineFixtures.HEARING, PipelineFixtures.D1, PipelineFixtures.DAY, AttendanceType.IN_PERSON);
    private static final String SHARE_PATH = PATH + "/" + PipelineFixtures.HEARING + "/" + PipelineFixtures.DAY;
    private static final String SHARE_TYPE = "application/vnd.hearing.shared-results+json";
    private static final CourtClerk CLERK = new CourtClerk(PipelineFixtures.SUBMITTER, "Synthetic", "Clerk");
    private static final ShareCommand SHARE = new ShareCommand(PipelineFixtures.SUBMITTER, "share-corr",
            PipelineFixtures.HEARING, PipelineFixtures.DAY, 3, CLERK, ShareLineBuilder.lines(
                    new HearingRowRef(PipelineFixtures.BULK, PipelineFixtures.HEARING),
                    PipelineFixtures.targetsWithOffences(), List.of(new TemplateLine(UUID.randomUUID(), List.of(),
                            UUID.randomUUID(), "WDN", "Synthetic", ResultLevel.OFFENCE, "F", null, null, List.of())),
                    PipelineFixtures.DAY, PipelineFixtures.DAY.plusDays(1), CLERK));
    private static final String SAVE_TYPE = "application/vnd.hearing.save-draft-result-v2+json";
    private static final UUID DEFINITION = UUID.fromString("20000000-0000-4000-8000-000000000001");
    private static final SaveCommand SAVE = new SaveCommand(PipelineFixtures.SUBMITTER, "save-corr",
            PipelineFixtures.HEARING, PipelineFixtures.DAY, 3, ((DraftBuilder.Built) DraftBuilder.lines(
                    new HearingRowRef(PipelineFixtures.BULK, PipelineFixtures.HEARING),
                    PipelineFixtures.targetsWithOffences(), List.of(new TemplateLine(UUID.randomUUID(), List.of(),
                            DEFINITION, "WDN", "Synthetic", ResultLevel.OFFENCE, "F", null, null, List.of())),
                    Map.of(DEFINITION, new ResultDefinition(DEFINITION, "Synthetic group", List.of(), List.of())),
                    PipelineFixtures.DAY)).lines());
    private static final SendWindow OPEN = new SendWindow(System.nanoTime(), Duration.ofHours(1),
            System.nanoTime() + Duration.ofHours(1).toNanos());

    @BeforeAll
    static void start() {
        WIREMOCK.start();
    }

    @AfterAll
    static void stop() {
        WIREMOCK.stop();
    }

    private static HearingCommandClient client(final String baseUrl, final Duration read) {
        return new HearingCommandClient(baseUrl, Duration.ofSeconds(2), read);
    }

    @ParameterizedTest
    @CsvSource({"202, Accepted", "401, Refused", "403, Refused", "408, Uncertain", "429, Uncertain",
        "500, Uncertain", "504, Uncertain", "302, Rejected", "400, Rejected", "404, Rejected", "409, Rejected",
        "415, Rejected"})
    void each_status_should_be_classified(final int status, final String kind) {
        WIREMOCK.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(status)));

        assertThat(client(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(5)).attendance(COMMAND, OPEN).getClass()
                .getSimpleName()).isEqualTo(kind);
    }

    @Test
    void a_reset_or_a_read_timeout_should_be_uncertain() {
        WIREMOCK.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        assertThat(client(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(5)).attendance(COMMAND, OPEN))
                .isInstanceOf(CallResult.Uncertain.class);

        WIREMOCK.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(202).withFixedDelay(1500)));
        assertThat(client(Loopback.baseUrl(WIREMOCK), Duration.ofMillis(200)).attendance(COMMAND, OPEN))
                .isEqualTo(new CallResult.Uncertain("failure=timeout"));
    }

    @Test
    void a_send_interrupted_should_be_uncertain_and_keep_the_interrupt() {
        final CallObserver observer = mock(CallObserver.class);
        WIREMOCK.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(202).withFixedDelay(1000)));
        final HearingCommandClient client = new HearingCommandClient(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2),
                Duration.ofSeconds(5), observer);

        Thread.currentThread().interrupt();
        final CallResult result = client.attendance(COMMAND, OPEN);
        final boolean interrupted = Thread.interrupted();

        assertThat(result).as("the request may already be on the wire")
                .isEqualTo(new CallResult.Uncertain("failure=reset"));
        assertThat(interrupted).as("the interrupt is set again").isTrue();
        assertThat(attempt(observer)).usingRecursiveComparison().ignoringFields("elapsed")
                .isEqualTo(expected(CallAttempt.Outcome.NO_ANSWER, null, "reset"));
    }

    @Test
    void a_request_should_time_out_when_its_answer_is_needed_before_the_read_timeout() {
        WIREMOCK.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(403).withFixedDelay(3000)));
        final long now = System.nanoTime();
        final SendWindow window = new SendWindow(now, Duration.ofSeconds(5), now + Duration.ofMillis(500).toNanos());

        final CallResult result = client(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(10)).attendance(COMMAND, window);
        final Duration took = Duration.ofNanos(System.nanoTime() - now);

        assertThat(result).as("the refusal arrives after the time left: it could no longer be recorded")
                .isEqualTo(new CallResult.Uncertain("failure=timeout"));
        assertThat(took).isLessThan(Duration.ofMillis(2500));
    }

    @Test
    void a_refused_connection_should_be_not_sent() throws IOException {
        final int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        assertThat(client(Loopback.baseUrl(closedPort), Duration.ofSeconds(5)).attendance(COMMAND, OPEN))
                .isEqualTo(new CallResult.NotSent("failure=connection-refused"));
        assertThat(UUID.fromString(PipelineFixtures.SUBMITTER.toString())).isNotNull();
    }

    private static CallAttempt attempt(final CallObserver observer) {
        final ArgumentCaptor<CallAttempt> attempt = ArgumentCaptor.forClass(CallAttempt.class);
        verify(observer).attemptEnded(attempt.capture());
        return attempt.getValue();
    }

    private static CallAttempt expected(final CallAttempt.Outcome outcome, final Integer status, final String kind) {
        return new CallAttempt("hearing", "hearing.update-defendant-attendance-on-hearing-day", "pipeline", "att",
                outcome, status, kind, Duration.ZERO, 1, true);
    }

    @ParameterizedTest
    @CsvSource({"202, SUCCESS", "403, REFUSED", "400, FAILED", "503, FAILED"})
    void each_answered_attempt_should_be_told_to_the_call_hook(final int status, final CallAttempt.Outcome outcome) {
        final CallObserver observer = mock(CallObserver.class);
        WIREMOCK.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(status)));

        new HearingCommandClient(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2), Duration.ofSeconds(5), observer)
                .attendance(COMMAND, OPEN);

        assertThat(attempt(observer)).usingRecursiveComparison().ignoringFields("elapsed")
                .isEqualTo(expected(outcome, status, null));
    }

    @Test
    void an_attempt_with_no_answer_should_be_told_to_the_call_hook_with_its_kind() throws IOException {
        final int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        final CallObserver refused = mock(CallObserver.class);
        new HearingCommandClient(Loopback.baseUrl(closedPort), Duration.ofSeconds(2), Duration.ofSeconds(5), refused)
                .attendance(COMMAND, OPEN);
        final CallObserver reset = mock(CallObserver.class);
        WIREMOCK.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        new HearingCommandClient(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2), Duration.ofSeconds(5), reset)
                .attendance(COMMAND, OPEN);
        final CallObserver guarded = mock(CallObserver.class);
        new HearingCommandClient(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2), Duration.ofSeconds(5), guarded)
                .attendance(COMMAND, new SendWindow(System.nanoTime() - Duration.ofSeconds(1).toNanos(),
                        Duration.ofMillis(1), System.nanoTime() + Duration.ofHours(1).toNanos()));

        assertThat(attempt(refused)).usingRecursiveComparison().ignoringFields("elapsed")
                .isEqualTo(expected(CallAttempt.Outcome.NO_ANSWER, null, "connect_failure"));
        assertThat(attempt(reset)).usingRecursiveComparison().ignoringFields("elapsed")
                .isEqualTo(expected(CallAttempt.Outcome.NO_ANSWER, null, "reset"));
        assertThat(attempt(guarded)).usingRecursiveComparison().ignoringFields("elapsed")
                .isEqualTo(expected(CallAttempt.Outcome.NO_ANSWER, null, "send_window"));
    }

    @Test
    void the_share_should_be_posted_to_the_hearing_day_as_the_submitter_with_its_exact_body() {
        WIREMOCK.stubFor(post(urlPathEqualTo(SHARE_PATH)).willReturn(aResponse().withStatus(202)));

        final CallResult result = client(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(5)).share(SHARE, OPEN);

        assertThat(result).isEqualTo(new CallResult.Accepted());
        WIREMOCK.verify(postRequestedFor(urlPathEqualTo(SHARE_PATH))
                .withHeader("Content-Type", equalTo(SHARE_TYPE))
                .withHeader("CJSCPPUID", equalTo(PipelineFixtures.SUBMITTER.toString()))
                .withHeader("CPPCLIENTCORRELATIONID", equalTo("share-corr"))
                .withHeader("Content-Length", equalTo(String.valueOf(ShareBody.json(SHARE)
                        .getBytes(StandardCharsets.UTF_8).length)))
                .withRequestBody(equalToJson(ShareBody.json(SHARE))));
    }

    @ParameterizedTest
    @CsvSource({"202, Accepted", "403, Refused", "503, Uncertain", "409, Rejected"})
    void each_share_status_should_be_classified(final int status, final String kind) {
        WIREMOCK.stubFor(post(urlPathEqualTo(SHARE_PATH)).willReturn(aResponse().withStatus(status)));

        assertThat(client(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(5)).share(SHARE, OPEN).getClass()
                .getSimpleName()).isEqualTo(kind);
    }

    @Test
    void a_share_past_its_send_window_should_be_not_sent_and_told_to_the_call_hook_as_the_share() {
        final CallObserver observer = mock(CallObserver.class);
        WIREMOCK.stubFor(post(urlPathEqualTo(SHARE_PATH)).willReturn(aResponse().withStatus(202)));

        final CallResult result = new HearingCommandClient(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2),
                Duration.ofSeconds(5), observer).share(SHARE, new SendWindow(System.nanoTime()
                - Duration.ofSeconds(1).toNanos(), Duration.ofMillis(1), System.nanoTime() + Duration.ofHours(1).toNanos()));

        assertThat(result).isEqualTo(new CallResult.NotSent("failure=send-window"));
        assertThat(attempt(observer)).usingRecursiveComparison().ignoringFields("elapsed")
                .isEqualTo(new CallAttempt("hearing", "hearing.share-days-results", "pipeline", "share",
                        CallAttempt.Outcome.NO_ANSWER, null, "send_window", Duration.ZERO, 1, true));
    }

    @Test
    void the_save_should_be_posted_to_the_hearing_day_as_the_submitter_with_its_exact_body() {
        WIREMOCK.stubFor(post(urlPathEqualTo(SHARE_PATH)).willReturn(aResponse().withStatus(202)));

        final CallResult result = client(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(5)).save(SAVE, OPEN);

        assertThat(result).isEqualTo(new CallResult.Accepted());
        WIREMOCK.verify(postRequestedFor(urlPathEqualTo(SHARE_PATH))
                .withHeader("Content-Type", equalTo(SAVE_TYPE))
                .withHeader("CJSCPPUID", equalTo(PipelineFixtures.SUBMITTER.toString()))
                .withHeader("CPPCLIENTCORRELATIONID", equalTo("save-corr"))
                .withHeader("Content-Length", equalTo(String.valueOf(DraftBody.json(SAVE)
                        .getBytes(StandardCharsets.UTF_8).length)))
                .withRequestBody(equalToJson(DraftBody.json(SAVE))));
    }

    @ParameterizedTest
    @CsvSource({"202, Accepted", "401, Refused", "403, Refused", "408, Uncertain", "429, Uncertain",
        "503, Uncertain", "504, Uncertain", "400, Rejected", "409, Rejected"})
    void each_save_status_should_be_classified(final int status, final String kind) {
        WIREMOCK.stubFor(post(urlPathEqualTo(SHARE_PATH)).willReturn(aResponse().withStatus(status)));

        assertThat(client(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(5)).save(SAVE, OPEN).getClass()
                .getSimpleName()).isEqualTo(kind);
    }

    @Test
    void a_save_reset_or_read_timeout_should_be_uncertain() {
        WIREMOCK.stubFor(post(urlPathEqualTo(SHARE_PATH))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        assertThat(client(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(5)).save(SAVE, OPEN))
                .isInstanceOf(CallResult.Uncertain.class);

        WIREMOCK.stubFor(post(urlPathEqualTo(SHARE_PATH)).willReturn(aResponse().withStatus(202).withFixedDelay(1500)));
        assertThat(client(Loopback.baseUrl(WIREMOCK), Duration.ofMillis(200)).save(SAVE, OPEN))
                .isEqualTo(new CallResult.Uncertain("failure=timeout"));
    }

    @Test
    void each_save_attempt_should_be_told_to_the_call_hook_as_the_save() {
        final CallObserver observer = mock(CallObserver.class);
        WIREMOCK.stubFor(post(urlPathEqualTo(SHARE_PATH)).willReturn(aResponse().withStatus(202)));

        new HearingCommandClient(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2), Duration.ofSeconds(5), observer)
                .save(SAVE, OPEN);

        assertThat(attempt(observer)).usingRecursiveComparison().ignoringFields("elapsed")
                .isEqualTo(new CallAttempt("hearing", "hearing.save-draft-result-v2", "pipeline", "save",
                        CallAttempt.Outcome.SUCCESS, 202, null, Duration.ZERO, 1, true));
    }
}

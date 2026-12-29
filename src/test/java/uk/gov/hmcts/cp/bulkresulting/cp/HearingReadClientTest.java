package uk.gov.hmcts.cp.bulkresulting.cp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.C1;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.COURT;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D1;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D2;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.DAY;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.HEARING;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.SUBMITTER;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import uk.gov.hmcts.cp.bulkresulting.pipeline.HearingRead;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallAttempt;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/** Hearing's three queries for the read step, against WireMock. Every fixture is synthetic. */
class HearingReadClientTest {

    private static final String QUERY = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String HEARING_PATH = QUERY + HEARING;
    private static final String DRAFT_PATH = QUERY + HEARING + "/2026-12-01/draft-result";
    private static final String SHARE_PATH = QUERY + HEARING + "/2026-12-01/share-results";
    private static final String HEARING_TYPE = "application/vnd.hearing.get.hearing+json";
    private static final String DRAFT_TYPE = "application/vnd.hearing.get-draft-result-v2+json";
    private static final String SHARE_TYPE = "application/vnd.hearing.get-share-result-v2+json";
    private static final UUID MASTER = UUID.fromString("d0000000-0000-4000-8000-0000000000aa");
    private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    private static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000002");
    private static final UUID L1 = UUID.fromString("10000000-0000-4000-8000-000000000001");
    private static final UUID L2 = UUID.fromString("10000000-0000-4000-8000-000000000002");
    private static final UUID CLERK = UUID.fromString("99999999-9999-4999-8999-999999999991");
    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());
    /** The blank line that ends a request head: CR LF CR LF, as the last four bytes read. */
    private static final int HEAD_END = 0x0D0A0D0A;
    private static final String HEARING_BODY = """
            {"hearing": {"id": "%s", "courtCentre": {"id": "%s"}, "hasSharedResults": false,
              "hearingDays": [{"sittingDay": "2026-12-01T10:00:00.000Z", "hasSharedResults": true}],
              "courtApplications": [],
              "prosecutionCases": [{"id": "%s", "defendants": [
                {"id": "%s", "masterDefendantId": "%s", "offences": [{"id": "%s"}, {"id": "%s"}]},
                {"id": "%s", "offences": []}]}]}}""".formatted(HEARING, COURT, C1, D1, MASTER, O1, O2, D2);

    private HearingReadClient client;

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
        client = new HearingReadClient(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2), Duration.ofSeconds(5));
    }

    private static void answer(final String path, final String body) {
        WIREMOCK.stubFor(get(urlPathEqualTo(path)).willReturn(okJson(body)));
    }

    @Nested
    @DisplayName("get.hearing")
    class GetHearing {

        @Test
        void hearing_should_be_read_as_the_submitter_with_the_exact_media_type_and_no_correlation_id() {
            answer(HEARING_PATH, HEARING_BODY);

            client.hearing(HEARING, SUBMITTER);

            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(HEARING_PATH))
                    .withHeader("Accept", equalTo(HEARING_TYPE))
                    .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", absent()));
        }

        @Test
        void hearing_should_map_the_fields_read_and_the_ids_in_hearings_order() {
            answer(HEARING_PATH, HEARING_BODY);

            assertThat(client.hearing(HEARING, SUBMITTER)).isEqualTo(new QueryResult.Ok<>(new HearingRead(COURT,
                    List.of(new HearingRead.Day(DAY, true)), false, false,
                    new ReadTargets(List.of(new ReadTargets.CaseTargets(C1, List.of(
                            new ReadTargets.DefendantTargets(D1, MASTER, List.of(O1, O2)),
                            new ReadTargets.DefendantTargets(D2, null, List.of()))))))));
        }

        /** The sitting day is the first 10 characters (004's consumed-apis.md), unlike a share line's date. */
        @ParameterizedTest
        @ValueSource(strings = {"2026-12-01", "2026-12-01T10:00:00.000Z", "2026-12-01T10:00:00+01:00"})
        void a_sitting_day_with_or_without_a_time_should_be_read_as_its_day(final String sittingDay) {
            answer(HEARING_PATH, """
                    {"hearing": {"id": "%s", "courtCentre": {"id": "%s"}, "hearingDays": [{"sittingDay": "%s"}]}}"""
                    .formatted(HEARING, COURT, sittingDay));

            assertThat(client.hearing(HEARING, SUBMITTER)).isEqualTo(new QueryResult.Ok<>(new HearingRead(COURT,
                    List.of(new HearingRead.Day(DAY, false)), false, false, new ReadTargets(List.of()))));
        }

        @Test
        void hearing_with_an_application_and_no_cases_should_say_so() {
            answer(HEARING_PATH, """
                    {"hearing": {"id": "%s", "courtCentre": {"id": "%s"}, "hasSharedResults": true,
                      "hearingDays": [{"sittingDay": "2026-12-01"}], "courtApplications": [{"id": "%s"}]}}"""
                    .formatted(HEARING, COURT, UUID.randomUUID()));

            assertThat(client.hearing(HEARING, SUBMITTER)).isEqualTo(new QueryResult.Ok<>(new HearingRead(COURT,
                    List.of(new HearingRead.Day(DAY, false)), true, true, new ReadTargets(List.of()))));
        }

        @ParameterizedTest
        @ValueSource(strings = {
            "{}",
            "{\"hearing\": null}",
            "{\"hearing\": []}",
            "{\"hearing\": {\"hearingDays\": []}}",
            "{\"hearing\": {\"courtCentre\": {\"id\": \"not-a-uuid\"}}}",
            "{\"hearing\": {\"courtCentre\": {\"id\": \"11111111-1111-4111-8111-111111111111\"},"
                + " \"hearingDays\": [{\"sittingDay\": \"1 Dec\"}]}}",
            "{\"hearing\": {\"courtCentre\": {\"id\": \"11111111-1111-4111-8111-111111111111\"},"
                + " \"prosecutionCases\": [{\"defendants\": []}]}}",
            "{\"hearing\": {\"courtCentre\": {\"id\": \"11111111-1111-4111-8111-111111111111\"},"
                + " \"prosecutionCases\": [{\"id\": \"c0000000-0000-4000-8000-000000000001\","
                + " \"defendants\": [{\"offences\": []}]}]}}",
            "{\"hearing\": {\"courtCentre\": {\"id\": \"11111111-1111-4111-8111-111111111111\"},"
                + " \"prosecutionCases\": [{\"id\": \"c0000000-0000-4000-8000-000000000001\","
                + " \"defendants\": [{\"id\": \"d0000000-0000-4000-8000-000000000001\", \"offences\": [{}]}]}]}}",
            "{\"hearing\": {\"courtCentre\": {\"id\": \"11111111-1111-4111-8111-111111111111\"},"
                + " \"prosecutionCases\": {}}}"
        })
        void hearing_with_an_answer_lacking_what_the_step_needs_should_be_unreadable(final String body) {
            answer(HEARING_PATH, body);

            assertThat(client.hearing(HEARING, SUBMITTER)).isEqualTo(new QueryResult.Unreadable<>());
        }

        @Test
        void hearing_with_an_empty_or_non_json_body_should_be_unreadable() {
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH)).willReturn(aResponse().withStatus(200)));
            assertThat(client.hearing(HEARING, SUBMITTER)).isEqualTo(new QueryResult.Unreadable<>());

            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH)).willReturn(aResponse().withStatus(200).withBody("<x>")));
            assertThat(client.hearing(HEARING, SUBMITTER)).isEqualTo(new QueryResult.Unreadable<>());
        }
    }

    @Nested
    @DisplayName("get-draft-result-v2")
    class GetDraft {

        @Test
        void draft_should_be_read_for_the_day_with_the_exact_media_type() {
            answer(DRAFT_PATH, "{\"targets\": []}");

            assertThat(client.draft(HEARING, DAY, SUBMITTER)).isEqualTo(new QueryResult.Ok<>(new HearingDraft.None(0)));
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(DRAFT_PATH))
                    .withHeader("Accept", equalTo(DRAFT_TYPE))
                    .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", absent()));
        }

        @Test
        void draft_should_be_classified_by_the_shared_parser() {
            answer(DRAFT_PATH, "{\"version\": 3, \"resultLines\": {\"99999999-9999-4999-8999-000000000001\": {}}}");
            assertThat(client.draft(HEARING, DAY, SUBMITTER))
                    .isEqualTo(new QueryResult.Ok<>(new HearingDraft.Versioned(3)));

            answer(DRAFT_PATH, "{\"version\": 3, \"resultLines\": {}}");
            assertThat(client.draft(HEARING, DAY, SUBMITTER)).isEqualTo(new QueryResult.Ok<>(new HearingDraft.None(3)));

            answer(DRAFT_PATH, "{\"body\": \"compressed\", \"__metadata__\": {}}");
            assertThat(client.draft(HEARING, DAY, SUBMITTER)).isEqualTo(new QueryResult.Ok<>(new HearingDraft.NotBulks()));

            answer(DRAFT_PATH, "{\"version\": \"3\"}");
            assertThat(client.draft(HEARING, DAY, SUBMITTER)).isEqualTo(new QueryResult.Unreadable<>());

            answer(DRAFT_PATH, "{\"something\": 1}");
            assertThat(client.draft(HEARING, DAY, SUBMITTER)).isEqualTo(new QueryResult.Unreadable<>());

            WIREMOCK.stubFor(get(urlPathEqualTo(DRAFT_PATH)).willReturn(aResponse().withStatus(200)));
            assertThat(client.draft(HEARING, DAY, SUBMITTER)).isEqualTo(new QueryResult.Unreadable<>());
        }
    }

    @Nested
    @DisplayName("get-share-result-v2")
    class GetShareResult {

        @Test
        void share_result_should_map_each_line_in_hearings_order() {
            answer(SHARE_PATH, """
                    {"resultLines": [
                      {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "2026-12-01",
                       "delegatedPowers": {"userId": "%s"}, "isDeleted": true},
                      {"resultLineId": "%s", "offenceId": "%s"},
                      {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "2026-12-01",
                       "disabled": true}]}""".formatted(L1, O1, CLERK, L2, O2, L2, O1));

            assertThat(client.shareResult(HEARING, DAY, SUBMITTER)).as("deleted and disabled lines kept, as shared")
                    .isEqualTo(new QueryResult.Ok<>(List.of(new ShareLine(L1, O1, DAY, CLERK),
                            new ShareLine(L2, O2, null, null), new ShareLine(L2, O1, DAY, null))));
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(SHARE_PATH))
                    .withHeader("Accept", equalTo(SHARE_TYPE))
                    .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", absent()));
        }

        @Test
        void share_result_with_no_lines_should_be_an_empty_list() {
            answer(SHARE_PATH, "{\"resultLines\": []}");
            assertThat(client.shareResult(HEARING, DAY, SUBMITTER)).isEqualTo(new QueryResult.Ok<>(List.of()));
        }

        /** A shared date is {@code yyyy-MM-dd} exactly: anything else is unreadable, never a shared line. */
        @ParameterizedTest
        @ValueSource(strings = {"\"2026-12-01garbage\"", "\"2026-12-01T09:00:00Z\"", "\"2026-12-01 \"",
            "\"2026-02-30\"", "\"01/12/2026\"", "\"\"", "20261201", "[2026, 12, 1]", "true", "{}"})
        void a_shared_date_that_is_not_exactly_an_iso_date_should_be_unreadable(final String sharedDate) {
            answer(SHARE_PATH, """
                    {"resultLines": [{"resultLineId": "%s", "offenceId": "%s", "sharedDate": %s}]}"""
                    .formatted(L1, O1, sharedDate));

            assertThat(client.shareResult(HEARING, DAY, SUBMITTER)).isEqualTo(new QueryResult.Unreadable<>());
        }

        @Test
        void a_null_shared_date_should_be_a_line_not_shared() {
            answer(SHARE_PATH, """
                    {"resultLines": [{"resultLineId": "%s", "offenceId": "%s", "sharedDate": null}]}"""
                    .formatted(L1, O1));

            assertThat(client.shareResult(HEARING, DAY, SUBMITTER))
                    .isEqualTo(new QueryResult.Ok<>(List.of(new ShareLine(L1, O1, null, null))));
        }

        /** Missing or null {@code resultLines} is a failed read, never "not shared" (dev team decision, 23 Dec 2026). */
        @ParameterizedTest
        @ValueSource(strings = {"{}", "{\"resultLines\": null}"})
        void share_result_with_missing_or_null_lines_should_be_unreadable(final String body) {
            answer(SHARE_PATH, body);

            assertThat(client.shareResult(HEARING, DAY, SUBMITTER)).isEqualTo(new QueryResult.Unreadable<>());
        }

        @ParameterizedTest
        @ValueSource(strings = {
            "[]",
            "{\"resultLines\": {}}",
            "{\"resultLines\": [{\"offenceId\": \"f0000000-0000-4000-8000-000000000001\"}]}",
            "{\"resultLines\": [{\"resultLineId\": \"10000000-0000-4000-8000-000000000001\"}]}",
            "{\"resultLines\": [{\"resultLineId\": \"10000000-0000-4000-8000-000000000001\","
                + " \"offenceId\": \"f0000000-0000-4000-8000-000000000001\", \"sharedDate\": \"yesterday\"}]}"
        })
        void share_result_lacking_what_the_rule_needs_should_be_unreadable(final String body) {
            answer(SHARE_PATH, body);

            assertThat(client.shareResult(HEARING, DAY, SUBMITTER)).isEqualTo(new QueryResult.Unreadable<>());
        }
    }

    @Nested
    @DisplayName("Call results (FR-034, query column): one request, no retry")
    class Results {

        @ParameterizedTest
        @CsvSource({"401, Refused", "403, Refused", "408, Unavailable", "429, Unavailable", "500, Unavailable",
            "502, Unavailable", "503, Unavailable", "504, Unavailable", "302, Rejected", "400, Rejected",
            "404, Rejected", "409, Rejected"})
        void each_status_should_be_classified_after_one_request(final int status, final String kind) {
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH)).willReturn(aResponse().withStatus(status)));
            WIREMOCK.stubFor(get(urlPathEqualTo(DRAFT_PATH)).willReturn(aResponse().withStatus(status)));
            WIREMOCK.stubFor(get(urlPathEqualTo(SHARE_PATH)).willReturn(aResponse().withStatus(status)));

            assertThat(client.hearing(HEARING, SUBMITTER).getClass().getSimpleName()).isEqualTo(kind);
            assertThat(client.draft(HEARING, DAY, SUBMITTER).getClass().getSimpleName()).isEqualTo(kind);
            assertThat(client.shareResult(HEARING, DAY, SUBMITTER).getClass().getSimpleName()).isEqualTo(kind);
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(HEARING_PATH)));
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(DRAFT_PATH)));
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(SHARE_PATH)));
        }

        @Test
        void the_status_should_be_carried_for_the_detail() {
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH)).willReturn(aResponse().withStatus(503)));
            assertThat(client.hearing(HEARING, SUBMITTER)).isEqualTo(new QueryResult.Unavailable<>("status=503"));

            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH)).willReturn(aResponse().withStatus(403)));
            assertThat(client.hearing(HEARING, SUBMITTER)).isEqualTo(new QueryResult.Refused<>(403));

            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH)).willReturn(aResponse().withStatus(404)));
            assertThat(client.hearing(HEARING, SUBMITTER)).isEqualTo(new QueryResult.Rejected<>(404));
        }

        @Test
        void a_read_timeout_or_a_reset_should_be_unavailable() {
            final HearingReadClient impatient = new HearingReadClient(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2),
                    Duration.ofMillis(200));
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH)).willReturn(okJson(HEARING_BODY).withFixedDelay(1500)));
            assertThat(impatient.hearing(HEARING, SUBMITTER)).isEqualTo(new QueryResult.Unavailable<>("failure=timeout"));

            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH))
                    .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
            assertThat(client.hearing(HEARING, SUBMITTER)).isEqualTo(new QueryResult.Unavailable<>("failure=reset"));
        }

        @Test
        void a_refused_connection_should_be_unavailable() throws IOException {
            final int closedPort;
            try (ServerSocket socket = new ServerSocket(0)) {
                closedPort = socket.getLocalPort();
            }

            assertThat(new HearingReadClient(Loopback.baseUrl(closedPort), Duration.ofSeconds(2), Duration.ofSeconds(5))
                    .hearing(HEARING, SUBMITTER)).isEqualTo(new QueryResult.Unavailable<>("failure=connection-refused"));
        }
    }

    @Nested
    @DisplayName("The call hook")
    class CallHook {

        private final CallObserver observer = mock(CallObserver.class);
        private final HearingReadClient observed = new HearingReadClient(Loopback.baseUrl(WIREMOCK),
                Duration.ofSeconds(2), Duration.ofSeconds(5), observer);

        /**
         * Sends a 200's headers and part of its body, then resets the connection. The socket's streams
         * close with the socket: closing one sooner would close the socket before the reset.
         */
        @SuppressWarnings("PMD.CloseResource")
        private static void answerHeadersThenReset(final ServerSocket stub) {
            try (Socket connection = stub.accept()) {
                final InputStream request = connection.getInputStream();
                int last4 = 0;
                int next = request.read();
                while (next >= 0 && last4 != HEAD_END) {
                    last4 = last4 << 8 | next;
                    next = last4 == HEAD_END ? next : request.read();
                }
                final OutputStream response = connection.getOutputStream();
                response.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 1000\r\n\r\n"
                        + "{\"hearing\": {").getBytes(StandardCharsets.ISO_8859_1));
                response.flush();
                TimeUnit.MILLISECONDS.sleep(200);
                connection.setSoLinger(true, 0);
            } catch (final IOException | InterruptedException stubFailure) {
                throw new IllegalStateException(stubFailure);
            }
        }

        private CallAttempt attempt() {
            final ArgumentCaptor<CallAttempt> attempt = ArgumentCaptor.forClass(CallAttempt.class);
            verify(observer).attemptEnded(attempt.capture());
            return attempt.getValue();
        }

        @Test
        void a_used_answer_should_be_told_with_the_operation_and_the_read_step() {
            answer(HEARING_PATH, HEARING_BODY);

            observed.hearing(HEARING, SUBMITTER);

            assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                    "hearing", "hearing.get.hearing", "pipeline", "read", CallAttempt.Outcome.SUCCESS, 200, null,
                    Duration.ZERO, 1, true));
        }

        @Test
        void an_unreadable_answer_should_be_told_as_failed_unreadable() {
            answer(DRAFT_PATH, "[]");

            observed.draft(HEARING, DAY, SUBMITTER);

            assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                    "hearing", "hearing.get-draft-result-v2", "pipeline", "read", CallAttempt.Outcome.FAILED, 200,
                    "unreadable", Duration.ZERO, 1, true));
        }

        @Test
        void an_unavailable_answer_should_be_told_with_its_status() {
            WIREMOCK.stubFor(get(urlPathEqualTo(SHARE_PATH)).willReturn(aResponse().withStatus(503)));

            observed.shareResult(HEARING, DAY, SUBMITTER);

            assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                    "hearing", "hearing.get-share-result-v2", "pipeline", "read", CallAttempt.Outcome.FAILED, 503,
                    null, Duration.ZERO, 1, true));
        }

        @Test
        void a_refusal_should_be_told_as_refused_with_its_status() {
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH)).willReturn(aResponse().withStatus(403)));

            observed.hearing(HEARING, SUBMITTER);

            assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                    "hearing", "hearing.get.hearing", "pipeline", "read", CallAttempt.Outcome.REFUSED, 403, null,
                    Duration.ZERO, 1, true));
        }

        @Test
        void a_refused_connection_should_be_told_as_no_answer_connect_failure() throws IOException {
            final int closedPort;
            try (ServerSocket socket = new ServerSocket(0)) {
                closedPort = socket.getLocalPort();
            }

            new HearingReadClient(Loopback.baseUrl(closedPort), Duration.ofSeconds(2), Duration.ofSeconds(5), observer)
                    .hearing(HEARING, SUBMITTER);

            assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                    "hearing", "hearing.get.hearing", "pipeline", "read", CallAttempt.Outcome.NO_ANSWER, null,
                    "connect_failure", Duration.ZERO, 1, true));
        }

        @Test
        void a_read_timeout_should_be_told_as_no_answer_timeout() {
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH)).willReturn(okJson(HEARING_BODY).withFixedDelay(1500)));

            new HearingReadClient(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2), Duration.ofMillis(200), observer)
                    .hearing(HEARING, SUBMITTER);

            assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                    "hearing", "hearing.get.hearing", "pipeline", "read", CallAttempt.Outcome.NO_ANSWER, null,
                    "timeout", Duration.ZERO, 1, true));
        }

        @Test
        void a_reset_should_be_told_as_no_answer_reset() {
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH))
                    .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            observed.hearing(HEARING, SUBMITTER);

            assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                    "hearing", "hearing.get.hearing", "pipeline", "read", CallAttempt.Outcome.NO_ANSWER, null,
                    "reset", Duration.ZERO, 1, true));
        }

        @Test
        void a_body_broken_after_a_2xx_status_should_be_told_as_no_answer_reset_not_success() throws Exception {
            final QueryResult<?> result;
            try (ServerSocket stub = new ServerSocket(0, 1, InetAddress.getByName(Loopback.ADDRESS))) {
                final Thread server = Thread.ofVirtual().start(() -> answerHeadersThenReset(stub));
                result = new HearingReadClient(Loopback.baseUrl(stub.getLocalPort()), Duration.ofSeconds(2),
                        Duration.ofSeconds(5), observer).hearing(HEARING, SUBMITTER);
                server.join(Duration.ofSeconds(5));
            }

            assertThat(result).isEqualTo(new QueryResult.Unavailable<>("failure=reset"));

            assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                    "hearing", "hearing.get.hearing", "pipeline", "read", CallAttempt.Outcome.NO_ANSWER, null,
                    "reset", Duration.ZERO, 1, true));
        }
    }
}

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

import com.github.benmanes.caffeine.cache.Ticker;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultDefinition;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallAttempt;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * Reference data's notepad parse for a short code on the hearing date, read for the save as the
 * submitter (004 contracts/consumed-apis.md, Reference data), classified by FR-034's query column and
 * held per batch. The answers have reference data's real shape (STE-42 captures), trimmed; values are
 * synthetic.
 */
class NotepadDefinitionsClientTest {

    private static final String PATH = "/referencedata-query-api/query/api/rest/referencedata/definition";
    private static final String TYPE = "application/vnd.referencedata.notepad.parse-result-definition+json";
    private static final String OPERATION = "referencedata.notepad.parse-result-definition";
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000001");
    private static final UUID OTHER_BULK = UUID.fromString("b0000000-0000-4000-8000-000000000002");
    private static final LocalDate ON = LocalDate.of(2026, 12, 1);
    private static final Duration HOLD = Duration.ofMinutes(15);
    private static final UUID PARENT = UUID.fromString("20000000-0000-4000-8000-000000000001");
    private static final UUID CHILD = UUID.fromString("20000000-0000-4000-8000-000000000002");
    private static final UUID DATE_PROMPT = UUID.fromString("40000000-0000-4000-8000-000000000001");
    private static final UUID ROOM_PROMPT = UUID.fromString("40000000-0000-4000-8000-000000000002");
    private static final UUID ADDRESS_PROMPT = UUID.fromString("40000000-0000-4000-8000-000000000003");
    /** A notepad answer as reference data gives it, trimmed: fields the draft does not read are ignored. */
    private static final String BODY = """
            {"resultLineId": "50000000-0000-4000-8000-000000000001", "originalText": "bwtd",
             "resultDefinitionId": "%s", "shortCode": "bwtd", "resultLevel": "O",
             "parts": [{"value": "Synthetic warrant", "state": "RESOLVED", "type": "RESULT"}],
             "childResultDefinitions": [{"code": "%s", "shortCode": "nhmc", "label": "Synthetic next hearing",
                                         "ruleType": "mandatory", "excludedFromResults": false}],
             "label": "Synthetic warrant", "resultDefinitionGroup": "Enforcement,bulkResulting",
             "promptChoices": [
               {"code": "%s", "promptOrder": 100, "promptRef": "HDATE", "label": "Date of hearing", "type": "DATE",
                "required": true, "hidden": false, "fixedList": [], "nameAddressList": []},
               {"code": "%s", "promptOrder": 300, "promptRef": "HCROOM", "label": "Courtroom", "type": "INT",
                "componentType": "HCROOM", "minValue": "1", "maxValue": "99"},
               {"code": "%s", "promptOrder": 400, "promptRef": "hCHOUSE", "label": "Courthouse",
                "type": "NAMEADDRESS", "componentLabel": "hCHOUSE",
                "children": [{"label": "Courthouse organisation name", "type": "TXT",
                              "promptRef": "hCHOUSEOrganisationName", "partName": "OrganisationName", "code": "%s"},
                             {"label": "Courthouse post code", "type": "TXT", "promptRef": "hCHOUSEPostCode",
                              "partName": "PostCode", "code": "%s"}],
                "nameAddressList": []}],
             "unscheduled": false}""".formatted(PARENT, CHILD, DATE_PROMPT, ROOM_PROMPT, ADDRESS_PROMPT,
            ADDRESS_PROMPT, ADDRESS_PROMPT);
    private static final ResultDefinition DEFINITION = new ResultDefinition(PARENT, "Enforcement,bulkResulting",
            List.of(new ResultDefinition.PromptChoice(DATE_PROMPT, "HDATE", "Date of hearing", "DATE", null, List.of()),
                    new ResultDefinition.PromptChoice(ROOM_PROMPT, "HCROOM", "Courtroom", "INT", "HCROOM", List.of()),
                    new ResultDefinition.PromptChoice(ADDRESS_PROMPT, "hCHOUSE", "Courthouse", "NAMEADDRESS", null,
                            List.of("hCHOUSEOrganisationName", "hCHOUSEPostCode"))),
            List.of(new ResultDefinition.Child(CHILD, "mandatory")));
    /** Reference data's answer for a short code it cannot resolve on the date: no definition. */
    private static final String UNRESOLVED = """
            {"originalText": "zzzz", "parts": [{"value": "zzzz", "state": "UNRESOLVED", "type": "TXT"}],
             "promptChoices": []}""";
    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());

    private CallObserver observer;
    private MovableTicker ticker;
    private NotepadDefinitionsClient notepad;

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
        ticker = new MovableTicker();
        notepad = client(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(5));
    }

    private NotepadDefinitionsClient client(final String baseUrl, final Duration readTimeout) {
        return new NotepadDefinitionsClient(baseUrl, Duration.ofSeconds(2), readTimeout, observer, HOLD, ticker);
    }

    private static void answer(final String shortCode, final ResponseDefinitionBuilder answer) {
        WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("originalText", equalTo(shortCode))
                .willReturn(answer));
    }

    private static void answer(final ResponseDefinitionBuilder answer) {
        answer("BWTD", answer);
    }

    private static int reads(final String shortCode) {
        return WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(PATH))
                .withQueryParam("originalText", equalTo(shortCode))).size();
    }

    private QueryResult<Optional<ResultDefinition>> read() {
        return notepad.definition("BWTD", ON, SUBMITTER);
    }

    private CallAttempt attempt() {
        final ArgumentCaptor<CallAttempt> attempt = ArgumentCaptor.forClass(CallAttempt.class);
        verify(observer).attemptEnded(attempt.capture());
        return attempt.getValue();
    }

    /** A Caffeine time source the test moves on by hand. */
    private static final class MovableTicker implements Ticker {

        private final AtomicLong nanos = new AtomicLong(1_000L);

        @Override
        public long read() {
            return nanos.get();
        }

        void advance(final Duration by) {
            nanos.addAndGet(by.toNanos());
        }
    }

    @Nested
    class OneRead {

        @Test
        void the_short_code_should_be_read_as_the_submitter_on_the_date_in_magistrates_with_the_exact_media_type() {
            answer(okJson(BODY));

            read();

            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(PATH))
                    .withQueryParam("originalText", equalTo("BWTD"))
                    .withQueryParam("orderedDate", equalTo("2026-12-01"))
                    .withQueryParam("hearingJurisdiction", equalTo("MAGISTRATES"))
                    .withHeader("Accept", equalTo(TYPE))
                    .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", absent()));
        }

        @Test
        void the_fields_read_should_be_mapped() {
            answer(okJson(BODY));

            assertThat(read()).isEqualTo(new QueryResult.Ok<>(Optional.of(DEFINITION)));
        }

        @Test
        void a_short_code_reference_data_cannot_resolve_should_be_no_definition() {
            answer(okJson(UNRESOLVED));

            assertThat(read()).isEqualTo(new QueryResult.Ok<>(Optional.empty()));
        }

        @Test
        void null_lists_and_fields_should_be_read_as_none() {
            answer(okJson("{\"resultDefinitionId\": \"" + PARENT + "\", \"promptChoices\": null,"
                    + " \"childResultDefinitions\": null, \"resultDefinitionGroup\": null}"));

            assertThat(read()).isEqualTo(new QueryResult.Ok<>(Optional.of(
                    new ResultDefinition(PARENT, null, List.of(), List.of()))));
        }

        @ParameterizedTest
        @CsvSource({"401, Refused", "403, Refused", "408, Unavailable", "429, Unavailable", "500, Unavailable",
            "503, Unavailable", "400, Rejected", "404, Rejected"})
        void each_status_should_be_classified(final int status, final String kind) {
            answer(aResponse().withStatus(status));

            assertThat(read().getClass().getSimpleName()).isEqualTo(kind);
        }

        @ParameterizedTest
        @ValueSource(strings = {"[]", "\"text\"",
            "{\"resultDefinitionId\": \"not-a-uuid\"}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\", \"promptChoices\": {}}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\", \"promptChoices\": [1]}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\", \"promptChoices\": [{}]}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\", \"promptChoices\": [{\"code\":"
                + " \"30000000-0000-4000-8000-000000000001\", \"promptRef\": \"HDATE\"}]}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\", \"promptChoices\": [{\"promptRef\":"
                + " \"HDATE\", \"type\": \"DATE\"}]}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\", \"promptChoices\": [{\"code\":"
                + " \"30000000-0000-4000-8000-000000000001\", \"type\": \"NAMEADDRESS\", \"children\": {}}]}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\","
                + " \"childResultDefinitions\": [{\"ruleType\": \"optional\"}]}"})
        void an_answer_lacking_what_the_save_needs_should_be_unreadable(final String body) {
            answer(okJson(body));

            assertThat(read()).isEqualTo(new QueryResult.Unreadable<>());
        }

        @Test
        void a_reset_should_be_unavailable() {
            answer(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER));

            assertThat(read()).isEqualTo(new QueryResult.Unavailable<>("failure=reset"));
        }

        @Test
        void a_read_timeout_should_be_unavailable_and_told_to_the_call_hook_as_the_reference_data_read() {
            answer(okJson(BODY).withFixedDelay(1500));

            assertThat(client(Loopback.baseUrl(WIREMOCK), Duration.ofMillis(200)).definition("BWTD", ON, SUBMITTER))
                    .isEqualTo(new QueryResult.Unavailable<>("failure=timeout"));
            assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                    "referencedata", OPERATION, "pipeline", "save", CallAttempt.Outcome.NO_ANSWER, null, "timeout",
                    Duration.ZERO, 1, true));
        }

        @Test
        void a_refused_connection_should_be_unavailable() throws IOException {
            final int closedPort;
            try (ServerSocket socket = new ServerSocket(0)) {
                closedPort = socket.getLocalPort();
            }

            assertThat(client(Loopback.baseUrl(closedPort), Duration.ofSeconds(5)).definition("BWTD", ON, SUBMITTER))
                    .isEqualTo(new QueryResult.Unavailable<>("failure=connection-refused"));
        }

        @Test
        void a_used_answer_should_be_told_to_the_call_hook_as_the_save_steps_reference_data_read() {
            answer(okJson(BODY));

            read();

            assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                    "referencedata", OPERATION, "pipeline", "save", CallAttempt.Outcome.SUCCESS, 200, null,
                    Duration.ZERO, 1, true));
        }

        @Test
        void the_single_read_should_never_be_held() {
            answer(okJson(BODY));

            read();
            read();

            assertThat(reads("BWTD")).isEqualTo(2);
        }
    }

    @Nested
    class HeldPerBatch {

        private QueryResult<Map<String, ResultDefinition>> definitions(final UUID bulkId,
                                                                       final List<String> shortCodes) {
            return notepad.definitions(bulkId, shortCodes, ON, SUBMITTER);
        }

        @Test
        void each_distinct_short_code_should_be_read_once_and_answered_by_short_code() {
            answer(okJson(BODY));
            answer("ZZZZ", okJson(UNRESOLVED));

            final QueryResult<Map<String, ResultDefinition>> result = definitions(BULK,
                    List.of("BWTD", "ZZZZ", "BWTD"));

            assertThat(result).as("a short code with no definition is absent")
                    .isEqualTo(new QueryResult.Ok<>(Map.of("BWTD", DEFINITION)));
            assertThat(List.of(reads("BWTD"), reads("ZZZZ"))).containsExactly(1, 1);
        }

        @Test
        void a_usable_answer_should_be_held_for_the_batch_until_the_hold_ends() {
            answer(okJson(BODY));
            answer("ZZZZ", okJson(UNRESOLVED));

            definitions(BULK, List.of("BWTD", "ZZZZ"));
            ticker.advance(HOLD.minusSeconds(1));
            definitions(BULK, List.of("BWTD", "ZZZZ"));

            assertThat(List.of(reads("BWTD"), reads("ZZZZ"))).as("held, the answer with no definition too")
                    .containsExactly(1, 1);

            ticker.advance(Duration.ofSeconds(2));
            definitions(BULK, List.of("BWTD"));

            assertThat(reads("BWTD")).as("read again once the hold has ended").isEqualTo(2);
        }

        @Test
        void another_batch_should_read_for_itself() {
            answer(okJson(BODY));

            definitions(BULK, List.of("BWTD"));
            definitions(OTHER_BULK, List.of("BWTD"));

            assertThat(reads("BWTD")).isEqualTo(2);
        }

        @Test
        void the_first_failed_read_should_be_the_result_and_never_held() {
            answer(okJson(BODY));
            answer("ZZZZ", aResponse().withStatus(503));
            answer("NEVER", okJson(UNRESOLVED));

            assertThat(definitions(BULK, List.of("BWTD", "ZZZZ", "NEVER")))
                    .isEqualTo(new QueryResult.Unavailable<>("status=503"));
            assertThat(reads("NEVER")).as("no read after the first failure").isZero();

            answer("ZZZZ", okJson(UNRESOLVED));

            assertThat(definitions(BULK, List.of("BWTD", "ZZZZ")))
                    .isEqualTo(new QueryResult.Ok<>(Map.of("BWTD", DEFINITION)));
            assertThat(List.of(reads("BWTD"), reads("ZZZZ"))).as("the usable answer held, the failed one read again")
                    .containsExactly(1, 2);
        }

        @ParameterizedTest
        @CsvSource({"403, Refused", "400, Rejected"})
        void a_refused_or_rejected_read_should_be_the_result(final int status, final String kind) {
            answer(aResponse().withStatus(status));

            assertThat(definitions(BULK, List.of("BWTD")).getClass().getSimpleName()).isEqualTo(kind);
        }

        @Test
        void an_unreadable_read_should_be_the_result() {
            answer(okJson("[]"));

            assertThat(definitions(BULK, List.of("BWTD"))).isEqualTo(new QueryResult.Unreadable<>());
        }

        @Test
        void hearings_of_a_batch_asking_at_once_should_share_one_read() throws Exception {
            answer(okJson(BODY).withFixedDelay(300));
            try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
                final List<CompletableFuture<QueryResult<Map<String, ResultDefinition>>>> asked = List.of(
                        CompletableFuture.supplyAsync(() -> definitions(BULK, List.of("BWTD")), pool),
                        CompletableFuture.supplyAsync(() -> definitions(BULK, List.of("BWTD")), pool),
                        CompletableFuture.supplyAsync(() -> definitions(BULK, List.of("BWTD")), pool),
                        CompletableFuture.supplyAsync(() -> definitions(BULK, List.of("BWTD")), pool));

                assertThat(asked).allSatisfy(each -> assertThat(each.get())
                        .isEqualTo(new QueryResult.Ok<>(Map.of("BWTD", DEFINITION))));
            }
            assertThat(reads("BWTD")).isEqualTo(1);
        }
    }
}

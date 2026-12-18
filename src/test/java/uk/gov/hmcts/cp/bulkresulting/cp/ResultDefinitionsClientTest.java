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

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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
 * Reference data's result definitions on the hearing date, read for the save as the submitter (004
 * contracts/consumed-apis.md, Reference data), classified by FR-034's query column. Synthetic values.
 */
class ResultDefinitionsClientTest {

    private static final String PATH = "/referencedata-query-api/query/api/rest/referencedata/result-definitions";
    private static final String TYPE = "application/vnd.referencedata.query-result-definitions-by-ids+json";
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final LocalDate ON = LocalDate.of(2026, 12, 1);
    private static final UUID PARENT = UUID.fromString("20000000-0000-4000-8000-000000000001");
    private static final UUID CHILD = UUID.fromString("20000000-0000-4000-8000-000000000002");
    private static final UUID PROMPT = UUID.fromString("40000000-0000-4000-8000-000000000001");
    private static final UUID PART = UUID.fromString("40000000-0000-4000-8000-000000000002");
    /** The by-ids answer as reference data gives it: children's rules in resultDefinitionRules, the other list null. */
    private static final String BODY = """
            {"resultDefinitions": [
              {"id": "%s", "resultDefinitionGroup": "Synthetic group", "label": "ignored",
               "prompts": [{"id": "%s", "reference": "dateToAttend", "type": "DATE"},
                           {"id": "%s", "reference": "addressLine1", "type": "ADDRESS",
                            "referenceDataKey": "attendAddress", "componentLabel": "Address"}],
               "childResultDefinitions": null,
               "resultDefinitionRules": [{"childResultDefinitionId": "%s", "ruleType": "mandatory"}]},
              {"id": "%s"}]}""".formatted(PARENT, PROMPT, PART, CHILD, CHILD);
    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());

    private CallObserver observer;
    private ResultDefinitionsClient client;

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
        client = new ResultDefinitionsClient(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2), Duration.ofSeconds(5),
                observer);
    }

    private static void answer(final ResponseDefinitionBuilder answer) {
        WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(answer));
    }

    private QueryResult<Map<UUID, ResultDefinition>> read() {
        return client.definitions(List.of(PARENT, CHILD), ON, SUBMITTER);
    }

    private CallAttempt attempt() {
        final ArgumentCaptor<CallAttempt> attempt = ArgumentCaptor.forClass(CallAttempt.class);
        verify(observer).attemptEnded(attempt.capture());
        return attempt.getValue();
    }

    @Test
    void definitions_should_be_read_as_the_submitter_on_the_date_for_the_ids_with_the_exact_media_type() {
        answer(okJson(BODY));

        read();

        WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(PATH))
                .withQueryParam("on", equalTo("2026-12-01"))
                .withQueryParam("ids", equalTo(PARENT + "," + CHILD))
                .withHeader("Accept", equalTo(TYPE))
                .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                .withHeader("CPPCLIENTCORRELATIONID", absent()));
    }

    @Test
    void definitions_should_map_the_fields_read_by_id() {
        answer(okJson(BODY));

        assertThat(read()).isEqualTo(new QueryResult.Ok<>(Map.of(
                PARENT, new ResultDefinition(PARENT, "Synthetic group", List.of(
                        new ResultDefinition.Prompt(PROMPT, "dateToAttend", "DATE", null, null),
                        new ResultDefinition.Prompt(PART, "addressLine1", "ADDRESS", "attendAddress", "Address")),
                        List.of(new ResultDefinition.Child(CHILD, "mandatory"))),
                CHILD, new ResultDefinition(CHILD, null, List.of(), List.of()))));
    }

    @Test
    void a_definition_missing_on_the_date_should_be_absent_from_the_answer() {
        answer(okJson("{\"resultDefinitions\": [{\"id\": \"" + PARENT + "\"}]}"));

        assertThat(read()).isEqualTo(new QueryResult.Ok<>(Map.of(PARENT,
                new ResultDefinition(PARENT, null, List.of(), List.of()))));
    }

    @Test
    void a_definition_repeated_in_the_answer_should_keep_the_first() {
        answer(okJson("{\"resultDefinitions\": [{\"id\": \"" + PARENT + "\", \"resultDefinitionGroup\": \"first\"},"
                + "{\"id\": \"" + PARENT + "\", \"resultDefinitionGroup\": \"second\"}]}"));

        assertThat(read()).isEqualTo(new QueryResult.Ok<>(Map.of(PARENT,
                new ResultDefinition(PARENT, "first", List.of(), List.of()))));
    }

    @Test
    void null_prompts_and_children_should_be_read_as_none() {
        answer(okJson("{\"resultDefinitions\": [{\"id\": \"" + PARENT + "\", \"prompts\": null,"
                + " \"resultDefinitionRules\": null}]}"));

        assertThat(read()).isEqualTo(new QueryResult.Ok<>(Map.of(PARENT,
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
    @ValueSource(strings = {"[]", "{}", "{\"resultDefinitions\": {}}", "{\"resultDefinitions\": [{}]}",
        "{\"resultDefinitions\": [{\"id\": \"not-a-uuid\"}]}",
        "{\"resultDefinitions\": [{\"id\": \"20000000-0000-4000-8000-000000000001\", \"prompts\": {}}]}",
        "{\"resultDefinitions\": [{\"id\": \"20000000-0000-4000-8000-000000000001\", \"prompts\": [{}]}]}",
        "{\"resultDefinitions\": [{\"id\": \"20000000-0000-4000-8000-000000000001\", \"prompts\": [{\"id\":"
            + " \"30000000-0000-4000-8000-000000000001\", \"reference\": \"dateToAttend\"}]}]}",
        "{\"resultDefinitions\": [{\"id\": \"20000000-0000-4000-8000-000000000001\", \"prompts\": [{\"id\":"
            + " \"30000000-0000-4000-8000-000000000001\", \"reference\": \"dateToAttend\", \"type\": null}]}]}",
        "{\"resultDefinitions\": [{\"id\": \"20000000-0000-4000-8000-000000000001\","
            + " \"resultDefinitionRules\": [{\"ruleType\": \"optional\"}]}]}"})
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

        assertThat(new ResultDefinitionsClient(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2),
                Duration.ofMillis(200), observer).definitions(List.of(PARENT), ON, SUBMITTER))
                .isEqualTo(new QueryResult.Unavailable<>("failure=timeout"));
        assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                "referencedata", "referencedata.query-result-definitions-by-ids", "pipeline", "save",
                CallAttempt.Outcome.NO_ANSWER, null, "timeout", Duration.ZERO, 1, true));
    }

    @Test
    void a_refused_connection_should_be_unavailable() throws IOException {
        final int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        assertThat(new ResultDefinitionsClient(Loopback.baseUrl(closedPort), Duration.ofSeconds(2),
                Duration.ofSeconds(5), observer).definitions(List.of(PARENT), ON, SUBMITTER))
                .isEqualTo(new QueryResult.Unavailable<>("failure=connection-refused"));
    }

    @Test
    void a_used_answer_should_be_told_to_the_call_hook_as_the_save_steps_reference_data_read() {
        answer(okJson(BODY));

        read();

        assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                "referencedata", "referencedata.query-result-definitions-by-ids", "pipeline", "save",
                CallAttempt.Outcome.SUCCESS, 200, null, Duration.ZERO, 1, true));
    }

    @Test
    void an_unavailable_answer_should_be_told_to_the_call_hook_with_its_status() {
        answer(aResponse().withStatus(503));

        read();

        assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                "referencedata", "referencedata.query-result-definitions-by-ids", "pipeline", "save",
                CallAttempt.Outcome.FAILED, 503, null, Duration.ZERO, 1, true));
    }
}

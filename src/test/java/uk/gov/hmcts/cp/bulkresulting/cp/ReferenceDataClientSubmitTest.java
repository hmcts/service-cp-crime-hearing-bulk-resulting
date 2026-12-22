package uk.gov.hmcts.cp.bulkresulting.cp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.template.ResultDefinitionFacts;

/**
 * Reference data's reads for the submit, as 003 contracts/consumed-apis.md says: the organisation unit
 * of the batch's court centre (read 2) and the template's result definitions on the hearing date
 * (read 6). Values are synthetic.
 */
@DisplayName("Reference data's reads for the submit")
class ReferenceDataClientSubmitTest {

    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final String CORRELATION = "correlation-1";
    private static final CallerContext CALLER = new CallerContext(USER, Optional.of(CORRELATION));
    private static final int ATTEMPTS = 3;
    private static final UUID COURT_CENTRE = UUID.fromString("c0000000-0000-4000-8000-000000000001");

    private final WireMockServer wireMock = new WireMockServer(wireMockOptions());
    private ReferenceDataClient client;

    @BeforeEach
    void start() {
        wireMock.start();
        client = new ReferenceDataClient(new CpHttpClient(baseUrl(wireMock), Duration.ofSeconds(1),
                Duration.ofSeconds(2), ATTEMPTS, Duration.ofMillis(1), Duration.ofMillis(1), wait -> {
                }));
    }

    @AfterEach
    void stop() {
        wireMock.stop();
    }

    private static void assertFailure(final Supplier<?> read, final CpDependencyException.Kind kind) {
        assertThatThrownBy(read::get).isInstanceOfSatisfying(CpDependencyException.class, failure -> {
            assertThat(failure.getKind()).isEqualTo(kind);
            assertThat(failure.getDependency()).isEqualTo("referencedata");
        });
    }

    @Nested
    @DisplayName("Organisation unit by id (read 2)")
    class OrganisationUnit {

        private static final String PATH = "/referencedata-query-api/query/api/rest/referencedata/organisation-units/"
                + COURT_CENTRE;
        private static final String ACCEPT = "application/vnd.referencedata.query.organisation-unit+json";

        private MappingBuilder unit() {
            return get(urlPathEqualTo(PATH));
        }

        private Optional<String> read() {
            return client.ouCode(COURT_CENTRE, CALLER);
        }

        @Test
        void ouCode_should_be_read_as_the_submitter_with_the_exact_media_type_and_the_correlation_id() {
            wireMock.stubFor(unit().willReturn(okJson("{\"id\":\"" + COURT_CENTRE + "\",\"oucode\":\"B01ZZ00\","
                    + "\"oucodeL3Name\":\"Synthetic Magistrates' Court\"}")));

            assertThat(read()).contains("B01ZZ00");
            wireMock.verify(1, getRequestedFor(urlPathEqualTo(PATH))
                    .withHeader("Accept", equalTo(ACCEPT))
                    .withHeader("CJSCPPUID", equalTo(USER))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(CORRELATION)));
        }

        @Test
        void ouCode_for_a_unit_reference_data_does_not_hold_should_be_absent() {
            wireMock.stubFor(unit().willReturn(aResponse().withStatus(404)));

            assertThat(read()).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"id\":\"c0000000-0000-4000-8000-000000000001\"}", "{\"oucode\":null}"})
        void ouCode_absent_from_the_unit_should_be_absent(final String body) {
            wireMock.stubFor(unit().willReturn(okJson(body)));

            assertThat(read()).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"oucode\":\"   \"}", "{\"oucode\":\"\"}", "{\"oucode\":42}",
            "{\"oucode\":[\"B01ZZ00\"]}", "[{\"oucode\":\"B01ZZ00\"}]", "\"B01ZZ00\""})
        void ouCode_blank_or_not_a_string_or_a_body_that_is_not_an_object_should_fail(final String body) {
            wireMock.stubFor(unit().willReturn(okJson(body)));

            assertFailure(this::read, CpDependencyException.Kind.BAD_RESPONSE);
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "   ", "null", " null "})
        void ouCode_from_a_2xx_answer_with_no_body_a_blank_body_or_json_null_should_fail_not_be_absent(
                final String body) {
            wireMock.stubFor(unit().willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody(body)));

            assertFailure(this::read, CpDependencyException.Kind.BAD_RESPONSE);
        }

        @ParameterizedTest
        @ValueSource(ints = {401, 403})
        void ouCode_refused_should_be_access_denied(final int status) {
            wireMock.stubFor(unit().willReturn(aResponse().withStatus(status)));

            assertFailure(this::read, CpDependencyException.Kind.ACCESS_DENIED);
            wireMock.verify(1, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @ParameterizedTest
        @ValueSource(ints = {408, 429, 503, 504})
        void ouCode_with_no_answer_after_the_retries_should_be_unavailable(final int status) {
            wireMock.stubFor(unit().willReturn(aResponse().withStatus(status)));

            assertFailure(this::read, CpDependencyException.Kind.UNAVAILABLE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void ouCode_with_a_reset_connection_after_the_retries_should_be_unavailable() {
            wireMock.stubFor(unit().willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertFailure(this::read, CpDependencyException.Kind.UNAVAILABLE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void ouCode_with_a_server_error_after_the_retries_should_fail() {
            wireMock.stubFor(unit().willReturn(aResponse().withStatus(500)));

            assertFailure(this::read, CpDependencyException.Kind.BAD_RESPONSE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }
    }

    @Nested
    @DisplayName("Result definitions by ids (template read 1, read 6)")
    class ResultDefinitionsById {

        private static final String PATH = "/referencedata-query-api/query/api/rest/referencedata/result-definitions";
        private static final String ACCEPT = "application/vnd.referencedata.query-result-definitions-by-ids+json";
        private static final LocalDate ON = LocalDate.of(2026, 12, 1);
        private static final UUID WDN = UUID.fromString("20000000-0000-4000-8000-000000000001");
        private static final UUID FINE = UUID.fromString("20000000-0000-4000-8000-000000000002");
        private static final UUID UNKNOWN = UUID.fromString("20000000-0000-4000-8000-000000000003");

        private static String entry(final UUID id, final String extra) {
            return "{\"id\": \"" + id + "\", \"shortCode\": \"WDN\", \"label\": \"Synthetic withdrawn\", \"level\": \"O\","
                    + " \"category\": \"F\", \"rank\": 1" + extra + "}";
        }

        private static String definitions(final String... entries) {
            return "{\"resultDefinitions\": [" + String.join(", ", entries) + "]}";
        }

        private void answer(final String body) {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson(body)));
        }

        private Map<UUID, ResultDefinitionFacts> read() {
            return client.validOn(ON, new LinkedHashSet<>(List.of(WDN, FINE)), CALLER);
        }

        @Test
        void validOn_should_ask_for_the_distinct_ids_on_the_date_as_the_submitter_with_the_exact_media_type() {
            answer(definitions());

            read();

            final List<LoggedRequest> requests = wireMock.findAll(getRequestedFor(urlPathEqualTo(PATH))
                    .withQueryParam("on", equalTo("2026-12-01"))
                    .withHeader("Accept", equalTo(ACCEPT))
                    .withHeader("CJSCPPUID", equalTo(USER))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(CORRELATION)));
            assertThat(requests).hasSize(1);
            final String ids = requests.getFirst().getUrl().replaceFirst(".*[?&]ids=([^&]*).*", "$1");
            assertThat(ids.split(",", -1)).containsExactlyInAnyOrder(WDN.toString(), FINE.toString());
        }

        @Test
        void validOn_should_read_each_definition_and_leave_out_an_id_with_none_on_the_date() {
            answer(definitions(entry(WDN, ", \"financial\": \"N\", \"resultDefinitionGroup\": \" Enforcement ,BulkResulting,\""
                    + ", \"excludedFromResults\": true"), entry(FINE, "")));

            final Map<UUID, ResultDefinitionFacts> facts = client.validOn(ON, Set.of(WDN, FINE, UNKNOWN), CALLER);

            assertThat(facts).containsOnlyKeys(WDN, FINE);
            assertThat(facts.get(WDN)).isEqualTo(new ResultDefinitionFacts(WDN, "WDN", "Synthetic withdrawn",
                    ResultLevel.OFFENCE, "F", "N", List.of("Enforcement", "BulkResulting"), true));
            assertThat(facts.get(FINE)).isEqualTo(new ResultDefinitionFacts(FINE, "WDN", "Synthetic withdrawn",
                    ResultLevel.OFFENCE, "F", null, List.of(), false));
        }

        @ParameterizedTest
        @CsvSource({"C, CASE", "D, DEFENDANT", "O, OFFENCE"})
        void validOn_should_read_each_level(final String level, final ResultLevel expected) {
            answer(definitions(entry(WDN, "").replace("\"level\": \"O\"", "\"level\": \"" + level + "\"")));

            assertThat(read().get(WDN)).extracting(ResultDefinitionFacts::level).isEqualTo(expected);
        }

        @Test
        void validOn_should_leave_out_a_definition_that_was_not_asked_for() {
            answer(definitions(entry(WDN, ""), entry(UNKNOWN, "")));

            assertThat(read()).containsOnlyKeys(WDN);
        }

        @Test
        void validOn_with_no_ids_should_ask_nothing() {
            assertThat(client.validOn(ON, Set.of(), CALLER)).isEmpty();
            wireMock.verify(0, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void validOn_with_no_definition_on_the_date_should_be_empty() {
            answer(definitions());

            assertThat(read()).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"{}", "{\"resultDefinitions\": null}", "{\"resultDefinitions\": {}}", "[]",
            "{\"resultDefinitions\": [\"x\"]}",
            "{\"resultDefinitions\": [{\"shortCode\": \"WDN\", \"label\": \"L\", \"level\": \"O\", \"category\": \"F\"}]}",
            "{\"resultDefinitions\": [{\"id\": \"not-a-uuid\", \"shortCode\": \"WDN\", \"label\": \"L\", \"level\": \"O\","
                + " \"category\": \"F\"}]}"})
        void validOn_with_no_definitions_array_or_an_entry_without_an_object_and_uuid_id_should_fail(final String body) {
            answer(body);

            assertFailure(this::read, CpDependencyException.Kind.BAD_RESPONSE);
        }

        @ParameterizedTest
        @ValueSource(strings = {"\"shortCode\": \"WDN\"|\"shortCode\": \" \"", "\"shortCode\": \"WDN\"|\"shortCode\": null",
            "\"shortCode\": \"WDN\", |", "\"label\": \"Synthetic withdrawn\"|\"label\": 7",
            "\"label\": \"Synthetic withdrawn\", |", "\"level\": \"O\"|\"level\": \"X\"", "\"level\": \"O\"|\"level\": \"o\"",
            "\"level\": \"O\", |", "\"category\": \"F\"|\"category\": null", "\"category\": \"F\", |"})
        void validOn_with_a_required_field_missing_or_wrong_should_fail(final String change) {
            final String[] parts = change.split("\\|", -1);
            answer(definitions(entry(WDN, "").replace(parts[0], parts[1])));

            assertFailure(this::read, CpDependencyException.Kind.BAD_RESPONSE);
        }

        @ParameterizedTest
        @ValueSource(strings = {", \"financial\": true", ", \"financial\": 1", ", \"resultDefinitionGroup\": [\"BulkResulting\"]",
            ", \"excludedFromResults\": \"true\"", ", \"excludedFromResults\": 0"})
        void validOn_with_an_optional_field_of_the_wrong_type_should_fail(final String extra) {
            answer(definitions(entry(WDN, extra)));

            assertFailure(this::read, CpDependencyException.Kind.BAD_RESPONSE);
        }

        @Test
        void validOn_with_optional_fields_null_should_read_them_as_absent() {
            answer(definitions(entry(WDN, ", \"financial\": null, \"resultDefinitionGroup\": null,"
                    + " \"excludedFromResults\": null")));

            assertThat(read().get(WDN)).isEqualTo(new ResultDefinitionFacts(WDN, "WDN", "Synthetic withdrawn",
                    ResultLevel.OFFENCE, "F", null, List.of(), false));
        }

        @ParameterizedTest
        @ValueSource(ints = {401, 403})
        void validOn_refused_should_be_access_denied(final int status) {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(status)));

            assertFailure(this::read, CpDependencyException.Kind.ACCESS_DENIED);
        }

        @ParameterizedTest
        @ValueSource(ints = {408, 429, 503, 504})
        void validOn_with_no_answer_after_the_retries_should_be_unavailable(final int status) {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(status)));

            assertFailure(this::read, CpDependencyException.Kind.UNAVAILABLE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void validOn_with_a_reset_connection_after_the_retries_should_be_unavailable() {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertFailure(this::read, CpDependencyException.Kind.UNAVAILABLE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @ParameterizedTest
        @ValueSource(ints = {404, 500})
        void validOn_with_any_other_error_should_fail(final int status) {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(status)));

            assertFailure(this::read, CpDependencyException.Kind.BAD_RESPONSE);
        }

        @Test
        void validOn_with_no_body_should_fail() {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(200)));

            assertFailure(this::read, CpDependencyException.Kind.BAD_RESPONSE);
        }
    }
}

package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * The parity gate of the template checks (003 User Story 3 scenario 8, SC-005; plan, Template checks:
 * Parity gate): the hearing user interface's own lines for each bulk result other than AECB, from the
 * synthetic captures under {@code parity/}, go through {@code POST /batches} in {@code enforce} and are
 * accepted, the stored template equal to the one sent; and each case of {@code parity/boundaries.json}
 * gives the outcome the hearing user interface's own validators give for the same input. Each fixture
 * carries the stubbed answer of read 1 ({@code resultDefinitions}) and of read 2 per short code
 * ({@code notepad}); the rest of the submit is stubbed as it answers for one hearing at the court on
 * the date. Read 1 in each capture is reference data's own definition from the CRA-435 reference
 * data patch of 22 Dec 2026; the rest of every fixture is synthetic.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "bulkresulting.submit.enabled=true", "bulkresulting.cp.initial-backoff=1ms",
    "bulkresulting.template-validation.mode=enforce"})
class TemplateParitySuiteIT {

    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final String COURT = "11111111-1111-4111-8111-111111111111";
    private static final String DAY = "2026-12-01";
    private static final String OU_CODE = "B01ZZ00";
    private static final UUID HEARING = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000002");
    private static final String DEFINITIONS_PATH =
            "/referencedata-query-api/query/api/rest/referencedata/result-definitions";
    private static final String NOTEPAD_PATH = "/referencedata-query-api/query/api/rest/referencedata/definition";
    /** Read 1 and read 2 answer only the submitter, asking with the exact media type. */
    private static final String DEFINITIONS_TYPE = "application/vnd.referencedata.query-result-definitions-by-ids+json";
    private static final String NOTEPAD_TYPE = "application/vnd.referencedata.notepad.parse-result-definition+json";
    private static final String ACCEPT = "Accept";
    private static final String CJSCPPUID = "CJSCPPUID";
    /** The captures accepted in {@code enforce}: one per bulk result captured, other than AECB (SC-005). */
    private static final List<String> FIXTURES = List.of("ACNOTE", "BWTD", "BWTD-HCROOM", "BWTU", "NBWT", "TEXT",
            "WDN");
    private static final String TEMPLATE = "template";
    private static final String PROBLEMS = "templateProblems";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");
    private static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient jdbc;

    @BeforeAll
    static void start() {
        POSTGRES.start();
        WIREMOCK.start();
    }

    @AfterAll
    static void stop() {
        WIREMOCK.stop();
        POSTGRES.stop();
    }

    @DynamicPropertySource
    static void properties(final DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> baseUrl(WIREMOCK));
        registry.add("authz.http.identity-url-template", () -> baseUrl(WIREMOCK)
                + "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions");
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetToDefaultMappings();
        WIREMOCK.resetRequests();
        jdbc.sql("DELETE FROM bulk_resulting_hearing").update();
        jdbc.sql("DELETE FROM bulk_resulting").update();
        stubTheSubmit();
    }

    // ---------------------------------------------------------------- fixtures

    private static JsonNode resource(final String path) {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return MAPPER.readTree(in);
        } catch (final IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    static List<String> captured() {
        return FIXTURES;
    }

    static List<Arguments> boundaries() {
        return StreamSupport.stream(resource("parity/boundaries.json").get("cases").spliterator(), false)
                .map(boundary -> Arguments.of(boundary.get("name").asString(), boundary))
                .toList();
    }

    // ---------------------------------------------------------------- stubs (synthetic)

    private static void stubReferenceData(final JsonNode fixture) {
        WIREMOCK.stubFor(get(urlPathEqualTo(DEFINITIONS_PATH)).atPriority(1)
                .withHeader(CJSCPPUID, equalTo(USER)).withHeader(ACCEPT, equalTo(DEFINITIONS_TYPE))
                .willReturn(okJson(fixture.get("resultDefinitions").toString())));
        for (final Map.Entry<String, JsonNode> notepad : fixture.get("notepad").properties()) {
            WIREMOCK.stubFor(get(urlPathEqualTo(NOTEPAD_PATH)).atPriority(1)
                .withHeader(CJSCPPUID, equalTo(USER)).withHeader(ACCEPT, equalTo(NOTEPAD_TYPE))
                    .withQueryParam("originalText", equalTo(notepad.getKey()))
                    .withQueryParam("orderedDate", equalTo(DAY))
                    .withQueryParam("hearingJurisdiction", equalTo("MAGISTRATES"))
                    .willReturn(okJson(notepad.getValue().toString())));
        }
    }

    private static void stubTheSubmit() {
        WIREMOCK.stubFor(get(urlPathEqualTo(
                "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions"))
                .willReturn(okJson("""
                        {"groups": [], "switchableRoles": [], "permissions": [{"permissionId": "%s",
                          "object": "Bulk resulting for Enforcement", "action": "Home page link"}]}"""
                        .formatted(UUID.randomUUID()))));
        WIREMOCK.stubFor(get(urlPathEqualTo("/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user"))
                .willReturn(okJson("""
                        {"userId": "%s", "firstName": "Synthetic", "lastName": "Clerk"}""".formatted(USER))));
        WIREMOCK.stubFor(get(urlPathEqualTo(
                "/referencedata-query-api/query/api/rest/referencedata/organisation-units/" + COURT)).atPriority(1)
                .willReturn(okJson("{\"id\": \"%s\", \"oucode\": \"%s\"}".formatted(COURT, OU_CODE))));
        WIREMOCK.stubFor(get(urlPathEqualTo("/hearing-query-api/query/api/rest/hearing/hearings/" + HEARING))
                .willReturn(okJson("""
                        {"hearing": {"id": "%s", "courtCentre": {"id": "%s"},
                          "hearingDays": [{"sittingDay": "%sT10:00:00.000Z"}],
                          "prosecutionCases": [{"id": "%s", "defendants": [{"id": "%s",
                            "offences": [{"id": "%s"}]}]}]}}"""
                        .formatted(HEARING, COURT, DAY, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()))));
        for (final String type : List.of("ENF", "ENF_AUTO")) {
            final String hearings = "ENF".equals(type) ? "{\"id\": \"" + HEARING + "\", \"hearingDays\": []}" : "";
            final int results = hearings.isEmpty() ? 0 : 1;
            WIREMOCK.stubFor(get(urlPathEqualTo("/listing-query-api/query/api/rest/listing/hearings/range-search"))
                    .atPriority(1).withQueryParam("businessType", equalTo(type))
                    .willReturn(okJson("{\"results\": %d, \"pageCount\": 1, \"hearings\": [%s]}"
                            .formatted(results, hearings))));
        }
    }

    // ---------------------------------------------------------------- the submit

    private HttpResponse<String> submit(final UUID bulkId, final JsonNode template) {
        final ObjectNode body = MAPPER.createObjectNode();
        body.put("bulkId", bulkId.toString());
        body.put("courtCentreId", COURT);
        body.put("hearingDate", DAY);
        body.putArray("hearingIds").add(HEARING.toString());
        body.set(TEMPLATE, template);
        try {
            return HTTP.send(HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting/batches"))
                    .header(CJSCPPUID, USER).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                    HttpResponse.BodyHandlers.ofString());
        } catch (final IOException failed) {
            throw new UncheckedIOException(failed);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private JsonNode storedTemplate(final UUID bulkId) {
        return MAPPER.readTree(jdbc.sql("SELECT template::text FROM bulk_resulting WHERE bulk_id = :b")
                .param("b", bulkId).query(String.class).single());
    }

    private int batches() {
        return jdbc.sql("SELECT count(*) FROM bulk_resulting").query(Integer.class).single();
    }

    private static List<String> named(final JsonNode answer) {
        final List<String> named = new ArrayList<>();
        answer.get(PROBLEMS).forEach(problem -> named.add(problem.get("lineIndex").asInt() + " "
                + problem.get("check").asString() + " " + problem.get("field").asString()));
        return named;
    }

    // ---------------------------------------------------------------- the gate

    @ParameterizedTest(name = "{0}")
    @MethodSource("captured")
    void the_hearing_user_interfaces_own_lines_should_be_accepted_in_enforce_and_stored_as_sent(final String name) {
        final JsonNode fixture = resource("parity/" + name + ".json");
        stubReferenceData(fixture);
        final UUID bulkId = UUID.randomUUID();

        final HttpResponse<String> response = submit(bulkId, fixture.get(TEMPLATE));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(storedTemplate(bulkId)).isEqualTo(fixture.get(TEMPLATE));
    }

    /**
     * Read 1 in each capture is reference data's own definition for the short code, as its by-ids
     * answer carries it (the CRA-435 reference data patch of 22 Dec 2026), not one made up from the
     * notepad answer: one definition per notepad answer, whose prompts include every prompt choice
     * the notepad answer names, with the same label, category and groups.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("captured")
    void each_captures_read_1_answer_should_be_reference_datas_own_definition(final String name) {
        final JsonNode fixture = resource("parity/" + name + ".json");
        assertThat(fixture.get("source").asString()).contains("CRA-435 reference data patch of 22 Dec 2026");
        final JsonNode definitions = fixture.get("resultDefinitions").get("resultDefinitions");
        assertThat(definitions).hasSize(fixture.get("notepad").size());
        for (final Map.Entry<String, JsonNode> notepad : fixture.get("notepad").properties()) {
            final JsonNode answer = notepad.getValue();
            final JsonNode definition = StreamSupport.stream(definitions.spliterator(), false)
                    .filter(entry -> entry.get("id").asString().equals(answer.get("resultDefinitionId").asString()))
                    .findFirst().orElseThrow();
            assertThat(definition.get("shortCode").asString()).isEqualTo(notepad.getKey());
            assertThat(definition.get("label").asString()).isEqualTo(answer.get("label").asString());
            assertThat(definition.get("category").asString()).isEqualTo(answer.get("category").asString());
            assertThat(definition.get("resultDefinitionGroup").asString())
                    .isEqualTo(answer.get("resultDefinitionGroup").asString());
            assertThat(definition.has("prompts")).as("the definition's own prompts").isTrue();
            final List<String> promptIds = StreamSupport.stream(definition.get("prompts").spliterator(), false)
                    .map(prompt -> prompt.get("id").asString()).toList();
            answer.get("promptChoices").forEach(choice -> assertThat(promptIds).contains(choice.get("code").asString()));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("boundaries")
    void each_boundary_case_should_give_the_hearing_user_interfaces_outcome(final String name,
                                                                              final JsonNode boundary) {
        stubReferenceData(boundary);
        final UUID bulkId = UUID.randomUUID();

        final HttpResponse<String> response = submit(bulkId, boundary.get(TEMPLATE));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(boundary.get("status").asInt());
        if (boundary.has("code")) {
            final JsonNode answer = MAPPER.readTree(response.body());
            assertThat(answer.get("code").asString()).isEqualTo(boundary.get("code").asString());
            assertThat(named(answer)).containsExactlyElementsOf(StreamSupport.stream(
                    boundary.get("problems").spliterator(), false).map(JsonNode::asString).toList());
            assertThat(batches()).as("nothing stored").isZero();
        } else {
            assertThat(storedTemplate(bulkId)).isEqualTo(boundary.get(TEMPLATE));
        }
    }
}

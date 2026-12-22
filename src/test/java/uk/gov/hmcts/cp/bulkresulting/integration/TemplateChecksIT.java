package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.NestedTestConfiguration;
import org.testcontainers.containers.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.telemetry.TemplateCheckMetrics;

/**
 * The template checks through {@code POST /batches} (003 User Story 3 scenarios 1 to 7 and 9, FR-012
 * to FR-019), once per template check mode, each mode a service of its own against a real,
 * Flyway-migrated Postgres and stubbed usersgroups, reference data, hearing and listing. The bulk guards
 * and the AECB refusal hold in every mode; a consistency difference refuses in {@code enforce}, is
 * logged without its values and counted in {@code log-only}, and is not looked for in {@code off}.
 * Nothing is stored on any refusal. Every fixture is synthetic.
 */
class TemplateChecksIT {

    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final String COURT = "11111111-1111-4111-8111-111111111111";
    private static final String DAY = "2026-12-01";
    private static final String OU_CODE = "B01ZZ00";
    private static final UUID HEARING = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");
    private static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));

    private static final String DEFINITIONS_PATH =
            "/referencedata-query-api/query/api/rest/referencedata/result-definitions";
    private static final String NOTEPAD_PATH = "/referencedata-query-api/query/api/rest/referencedata/definition";
    /** Read 1 and read 2 answer only the submitter, asking with the exact media type. */
    private static final String DEFINITIONS_TYPE = "application/vnd.referencedata.query-result-definitions-by-ids+json";
    private static final String NOTEPAD_TYPE = "application/vnd.referencedata.notepad.parse-result-definition+json";
    private static final String ACCEPT = "Accept";
    private static final String CJSCPPUID = "CJSCPPUID";

    private static final String WDN = "e0000000-0000-4000-8000-000000000001";
    private static final String TEXT = "e0000000-0000-4000-8000-000000000002";
    private static final String FINE = "e0000000-0000-4000-8000-000000000003";
    private static final String OTHER = "e0000000-0000-4000-8000-000000000004";
    private static final String AECB = "e0000000-0000-4000-8000-000000000005";
    private static final String NEXH = "e0000000-0000-4000-8000-000000000006";
    private static final String CHILD = "e0000000-0000-4000-8000-000000000007";
    private static final String EXCLUDED = "e0000000-0000-4000-8000-000000000008";
    private static final String MANDATORY = "e0000000-0000-4000-8000-000000000009";
    private static final String REASON = "e1000000-0000-4000-8000-000000000001";
    private static final String COUNT = "e1000000-0000-4000-8000-000000000002";
    private static final String UNTIL = "e1000000-0000-4000-8000-000000000003";
    private static final String TEXT_PROMPT = "e1000000-0000-4000-8000-000000000004";
    private static final String REASON_PROMPT = prompt(REASON, "reason", "Reason", "Fine paid in full");
    private static final String CODE = "code";
    private static final String PROBLEMS = "templateProblems";
    private static final String MODE_PROPERTY = "bulkresulting.template-validation.mode=";
    private static final String SUBMIT_ENABLED = "bulkresulting.submit.enabled=true";
    private static final String FAST_RETRIES = "bulkresulting.cp.initial-backoff=1ms";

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

    // ---------------------------------------------------------------- template lines (synthetic)

    private static String prompt(final String id, final String promptRef, final String label, final String value) {
        return """
                {"id": "%s", "promptRef": "%s", "label": "%s", "value": "%s"}""".formatted(id, promptRef, label, value);
    }

    private static String line(final String lineId, final List<String> children, final String definition,
                               final String shortCode, final String label, final String category,
                               final String... prompts) {
        final String links = String.join(",", children.stream().map(child -> "\"" + child + "\"").toList());
        return """
                {"lineId": "%s", "childLineIds": [%s], "resultDefinitionId": "%s", "shortCode": "%s",
                 "resultLabel": "%s", "level": "OFFENCE", "category": "%s", "prompts": [%s]}"""
                .formatted(lineId, links, definition, shortCode, label, category, String.join(",", prompts));
    }

    private static String withdrawn(final String lineId, final String label, final String... prompts) {
        return line(lineId, List.of(), WDN, "WDN", label, "F", prompts);
    }

    /** The withdrawn line exactly as reference data defines it, with its one required prompt. */
    private static String withdrawn() {
        return withdrawn(newId(), "Synthetic withdrawn", REASON_PROMPT);
    }

    private static String plain(final String definition, final String shortCode, final String label) {
        return line(newId(), List.of(), definition, shortCode, label, "F");
    }

    private static String textAlone() {
        return line(newId(), List.of(), TEXT, "TEXT", "Synthetic text", "A",
                prompt(TEXT_PROMPT, "text", "Text", "Synthetic free text"));
    }

    private static String newId() {
        return UUID.randomUUID().toString();
    }

    private static String body(final UUID bulkId, final String... lines) {
        return """
                {"bulkId": "%s", "courtCentreId": "%s", "hearingDate": "%s", "hearingIds": ["%s"], "template": [%s]}"""
                .formatted(bulkId, COURT, DAY, HEARING, String.join(",", lines));
    }

    // ---------------------------------------------------------------- reference data (synthetic)

    private static String definition(final String id, final String shortCode, final String label,
                                     final String category, final String financial, final String groups) {
        return """
                {"id": "%s", "shortCode": "%s", "label": "%s", "level": "O", "category": "%s", "financial": "%s",
                 "resultDefinitionGroup": "%s"}""".formatted(id, shortCode, label, category, financial, groups);
    }

    private static void stubReferenceData() {
        final String bulk = "Enforcement,BulkResulting";
        WIREMOCK.stubFor(get(urlPathEqualTo(DEFINITIONS_PATH)).atPriority(1)
                .withHeader(CJSCPPUID, equalTo(USER)).withHeader(ACCEPT, equalTo(DEFINITIONS_TYPE))
                .willReturn(okJson(
                "{\"resultDefinitions\": [" + String.join(",",
                        definition(WDN, "WDN", "Synthetic withdrawn", "F", "N", bulk),
                        definition(TEXT, "TEXT", "Synthetic text", "A", "N", bulk),
                        definition(FINE, "FINE", "Synthetic fine", "F", "Y", bulk),
                        definition(OTHER, "OTHER", "Synthetic other", "F", "N", "Enforcement"),
                        definition(AECB, "AECB", "Synthetic AEC", "F", "N", bulk),
                        definition(NEXH, "NEXH", "Synthetic next hearing", "F", "N", "Listing"),
                        definition(CHILD, "CHLD", "Synthetic child", "F", "N", bulk),
                        definition(EXCLUDED, "EXCL", "Synthetic excluded", "F", "N", bulk),
                        definition(MANDATORY, "MAND", "Synthetic mandatory", "F", "N", bulk)) + "]}")));
        stubNotepad("WDN", """
                {"resultDefinitionId": "%s", "promptChoices": [
                  {"code": "%s", "promptRef": "reason", "label": "Reason", "type": "TXT", "required": true},
                  {"code": "%s", "promptRef": "count", "label": "Count", "type": "INT", "minValue": "1",
                   "maxValue": "10"},
                  {"code": "%s", "promptRef": "until", "label": "Until", "type": "DATE", "futureDate": true}],
                 "childResultDefinitions": [{"code": "%s", "shortCode": "CHLD", "ruleType": "optional"}]}"""
                .formatted(WDN, REASON, COUNT, UNTIL, CHILD));
        stubNotepad("TEXT", """
                {"resultDefinitionId": "%s", "promptChoices": [
                  {"code": "%s", "promptRef": "text", "label": "Text", "type": "TXT", "required": true}]}"""
                .formatted(TEXT, TEXT_PROMPT));
        stubNotepad("FINE", plainNotepad(FINE));
        stubNotepad("OTHER", plainNotepad(OTHER));
        stubNotepad("CHLD", plainNotepad(CHILD));
        stubNotepad("EXCL", """
                {"resultDefinitionId": "%s", "excludedFromResults": true}""".formatted(EXCLUDED));
        stubNotepad("MAND", """
                {"resultDefinitionId": "%s",
                 "childResultDefinitions": [{"code": "%s", "shortCode": "CHLD", "ruleType": "mandatory"}]}"""
                .formatted(MANDATORY, CHILD));
    }

    private static String plainNotepad(final String id) {
        return "{\"resultDefinitionId\": \"" + id + "\", \"promptChoices\": [], \"childResultDefinitions\": []}";
    }

    private static void stubNotepad(final String shortCode, final String answer) {
        WIREMOCK.stubFor(get(urlPathEqualTo(NOTEPAD_PATH)).atPriority(1)
                .withHeader(CJSCPPUID, equalTo(USER)).withHeader(ACCEPT, equalTo(NOTEPAD_TYPE))
                .withQueryParam("originalText", equalTo(shortCode))
                .withQueryParam("orderedDate", equalTo(DAY))
                .withQueryParam("hearingJurisdiction", equalTo("MAGISTRATES"))
                .willReturn(okJson(answer)));
    }

    /** Reference data gives no answer for a short code's notepad definition, even after the retries. */
    private static void notepadDown(final String shortCode) {
        WIREMOCK.stubFor(get(urlPathEqualTo(NOTEPAD_PATH)).atPriority(0)
                .withQueryParam("originalText", equalTo(shortCode)).willReturn(aResponse().withStatus(503)));
    }

    /** Read 1 answers the submitter with this response, whatever the ids asked for. */
    private static void definitionsAnswer(final ResponseDefinitionBuilder answer) {
        WIREMOCK.stubFor(get(urlPathEqualTo(DEFINITIONS_PATH)).atPriority(0).willReturn(answer));
    }

    private static int notepadReads() {
        return WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(NOTEPAD_PATH))).size();
    }

    // ---------------------------------------------------------------- the rest of the submit (synthetic)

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

    // ---------------------------------------------------------------- answers

    private static List<String> named(final JsonNode answer) {
        final List<String> named = new ArrayList<>();
        answer.get(PROBLEMS).forEach(problem -> named.add(problem.get("lineIndex").asInt() + " "
                + problem.get("check").asString() + " " + problem.get("field").asString()));
        return named;
    }

    /** Read 1 failing at submit: refused by reference data, down after the retries, or unreadable. */
    static List<Arguments> definitionsFailures() {
        return List.of(
                Arguments.of("refused", aResponse().withStatus(403), 403, "DEPENDENCY_ACCESS_DENIED"),
                Arguments.of("down after the retries", aResponse().withStatus(503), 503, "DEPENDENCY_UNAVAILABLE"),
                Arguments.of("unreadable", okJson("{\"resultDefinitions\": {}}"), 502, "DEPENDENCY_FAILED"));
    }

    /**
     * What every mode shares: the service, the stubs and the checks made in every mode (the bulk
     * guards, the AECB refusal, and a template that matches reference data accepted).
     */
    abstract static class EveryMode {

        @LocalServerPort
        private int port;

        @Autowired
        private JdbcClient jdbc;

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
            stubReferenceData();
        }

        /** The mode this service runs in, as stored on its batches. */
        abstract String mode();

        HttpResponse<String> submit(final String json) {
            try {
                return HTTP.send(HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting/batches"))
                        .header(CJSCPPUID, USER).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
            } catch (final IOException failed) {
                throw new UncheckedIOException(failed);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }

        int batches() {
            return jdbc.sql("SELECT count(*) FROM bulk_resulting").query(Integer.class).single();
        }

        String storedMode(final UUID bulkId) {
            return jdbc.sql("SELECT template_validation_mode FROM bulk_resulting WHERE bulk_id = :b")
                    .param("b", bulkId).query(String.class).single();
        }

        /** Asserts a 400 with the code and the problems named, in order, and nothing stored. */
        JsonNode refused(final HttpResponse<String> response, final String code, final String... named) {
            assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
            final JsonNode answer = MAPPER.readTree(response.body());
            assertThat(answer.get(CODE).asString()).isEqualTo(code);
            assertThat(answer.get("type").asString()).isEqualTo("about:blank");
            assertThat(named(answer)).containsExactly(named);
            answer.get(PROBLEMS).forEach(problem -> assertThat(problem.get("hearingDate").asString()).isEqualTo(DAY));
            assertThat(batches()).as("nothing stored").isZero();
            return answer;
        }

        void accepted(final HttpResponse<String> response, final UUID bulkId) {
            assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
            assertThat(storedMode(bulkId)).isEqualTo(mode());
        }

        @Test
        void a_template_matching_reference_data_should_be_accepted_with_the_mode_stored() {
            final UUID bulkId = UUID.randomUUID();

            accepted(submit(body(bulkId, withdrawn())), bulkId);
        }

        @Test
        void a_template_of_text_alone_should_be_accepted() {
            final UUID bulkId = UUID.randomUUID();

            accepted(submit(body(bulkId, textAlone())), bulkId);
        }

        @Test
        void a_line_out_of_the_bulk_group_and_a_financial_line_should_be_template_invalid() {
            final JsonNode answer = refused(submit(body(UUID.randomUUID(), plain(OTHER, "OTHER", "Synthetic other"),
                    plain(FINE, "FINE", "Synthetic fine"))), "TEMPLATE_INVALID",
                    "0 NOT_BULK_RESULT resultDefinitionId", "1 FINANCIAL_RESULT resultDefinitionId");
            assertThat(answer.get(PROBLEMS).get(0).get("sent").asString()).isEqualTo(OTHER);
        }

        @Test
        void the_ordinary_aecb_template_should_be_aecb_not_supported_naming_only_its_lines() {
            final String nextHearingId = newId();
            final String aecb = line(newId(), List.of(nextHearingId), AECB, "AECB", "Synthetic AEC", "F");
            final String nextHearing = line(nextHearingId, List.of(), NEXH, "NEXH", "Synthetic next hearing", "F");

            refused(submit(body(UUID.randomUUID(), aecb, nextHearing, withdrawn())), "AECB_NOT_SUPPORTED",
                    "0 NEXT_HEARING_RESULT shortCode", "1 NEXT_HEARING_RESULT shortCode");
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("uk.gov.hmcts.cp.bulkresulting.integration.TemplateChecksIT#definitionsFailures")
        void a_failed_result_definitions_read_should_refuse_the_submit_in_every_mode(
                final String failure, final ResponseDefinitionBuilder answer, final int status, final String code) {
            definitionsAnswer(answer);

            final HttpResponse<String> response = submit(body(UUID.randomUUID(), plain(FINE, "FINE", "Synthetic fine"),
                    withdrawn()));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
            assertThat(MAPPER.readTree(response.body()).get(CODE).asString()).isEqualTo(code);
            assertThat(batches()).as("nothing stored").isZero();
            assertThat(notepadReads()).as("no notepad read after a failed read 1").isZero();
        }

        @Test
        void an_aecb_template_with_a_financial_line_should_still_be_aecb_not_supported() {
            refused(submit(body(UUID.randomUUID(), plain(FINE, "FINE", "Synthetic fine"),
                    plain(AECB, "AECB", "Synthetic AEC"))), "AECB_NOT_SUPPORTED", "1 NEXT_HEARING_RESULT shortCode");
            assertThat(notepadReads()).as("decided before the notepad read").isZero();
        }
    }

    @Nested
    @DisplayName("enforce: every difference refuses (US3 sc 3, 4, 9)")
    @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {SUBMIT_ENABLED, FAST_RETRIES, MODE_PROPERTY + "enforce"})
    class EnforceMode extends EveryMode {

        @Override
        String mode() {
            return "enforce";
        }

        static List<Arguments> faults() {
            final String lineId = newId();
            final String childId = newId();
            return List.of(
                    Arguments.of("a label that differs", List.of(withdrawn(newId(), "Wrong label", REASON_PROMPT)),
                            "0 LINE_FIELD resultLabel"),
                    Arguments.of("a prompt the definition does not hold", List.of(withdrawn(newId(),
                            "Synthetic withdrawn", REASON_PROMPT, prompt(newId(), "stray", "Stray", "x"))),
                            "0 PROMPT prompts[1].id"),
                    Arguments.of("a required prompt missing", List.of(withdrawn(newId(), "Synthetic withdrawn")),
                            "0 PROMPT prompts"),
                    Arguments.of("a value out of its bounds", List.of(withdrawn(newId(), "Synthetic withdrawn",
                            REASON_PROMPT, prompt(COUNT, "count", "Count", "11"))), "0 PROMPT_VALUE prompts[1].value"),
                    Arguments.of("a future date not after the hearing date", List.of(withdrawn(newId(),
                            "Synthetic withdrawn", REASON_PROMPT, prompt(UNTIL, "until", "Until", DAY))),
                            "0 PROMPT_VALUE prompts[1].value"),
                    Arguments.of("a child the definition does not allow", List.of(
                            line(newId(), List.of(childId), WDN, "WDN", "Synthetic withdrawn", "F", REASON_PROMPT),
                            line(childId, List.of(), TEXT, "TEXT", "Synthetic text", "A",
                                    prompt(TEXT_PROMPT, "text", "Text", "Synthetic free text"))),
                            "0 STRUCTURE childLineIds[0]"),
                    Arguments.of("a mandatory child missing", List.of(plain(MANDATORY, "MAND", "Synthetic mandatory")),
                            "0 STRUCTURE childLineIds"),
                    Arguments.of("a result excluded from results", List.of(plain(EXCLUDED, "EXCL", "Synthetic excluded")),
                            "0 STRUCTURE resultDefinitionId"),
                    Arguments.of("two lines with one id", List.of(withdrawn(lineId, "Synthetic withdrawn", REASON_PROMPT),
                            withdrawn(lineId, "Synthetic withdrawn", REASON_PROMPT)), "1 TEMPLATE_LINK lineId"),
                    Arguments.of("a link to no line", List.of(line(newId(), List.of(newId()), WDN, "WDN",
                            "Synthetic withdrawn", "F", REASON_PROMPT)), "0 TEMPLATE_LINK childLineIds[0]"));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("faults")
        void each_fault_should_be_template_invalid_naming_it(final String fault, final List<String> lines,
                                                              final String named) {
            refused(submit(body(UUID.randomUUID(), lines.toArray(String[]::new))), "TEMPLATE_INVALID", named);
        }

        @Test
        void every_problem_should_be_listed_in_line_order_then_check_order_with_its_values() {
            final String lineId = newId();
            final String first = withdrawn(lineId, "Wrong label", REASON_PROMPT, prompt(COUNT, "count", "Count", "11"));
            final String repeat = line(lineId, List.of(), OTHER, "OTHER", "Also wrong", "F");

            final JsonNode answer = refused(submit(body(UUID.randomUUID(), first, repeat)), "TEMPLATE_INVALID",
                    "0 LINE_FIELD resultLabel", "0 PROMPT_VALUE prompts[1].value", "1 NOT_BULK_RESULT resultDefinitionId",
                    "1 LINE_FIELD resultLabel", "1 TEMPLATE_LINK lineId");
            final JsonNode label = answer.get(PROBLEMS).get(0);
            assertThat(label.get("expected").asString()).isEqualTo("Synthetic withdrawn");
            assertThat(label.get("sent").asString()).isEqualTo("Wrong label");
        }

        @Test
        void a_notepad_outage_should_be_503_even_with_another_line_failing_a_guard() {
            notepadDown("WDN");

            final HttpResponse<String> response = submit(body(UUID.randomUUID(), plain(FINE, "FINE", "Synthetic fine"),
                    withdrawn()));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
            assertThat(MAPPER.readTree(response.body()).get(CODE).asString()).isEqualTo("DEPENDENCY_UNAVAILABLE");
            assertThat(batches()).isZero();
        }
    }

    @Nested
    @DisplayName("log-only: differences logged without values and counted (US3 sc 5, 9)")
    @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {SUBMIT_ENABLED, FAST_RETRIES, MODE_PROPERTY + "log-only"})
    class LogOnlyMode extends EveryMode {

        private static final String MARKED_LABEL = "Marker label 4f1c";
        private static final String MARKED_VALUE = "987654321";

        @Autowired
        private MeterRegistry meters;

        @Override
        String mode() {
            return "log-only";
        }

        private double counted(final String check) {
            return meters.counter(TemplateCheckMetrics.COUNTER, "check", check).count();
        }

        @Test
        void differences_should_be_accepted_each_logged_once_without_its_value_and_counted_by_check() {
            final UUID bulkId = UUID.randomUUID();
            final double labels = counted("LINE_FIELD");
            final double values = counted("PROMPT_VALUE");
            final List<HttpResponse<String>> answered = new ArrayList<>();

            final List<String> lines = CapturedLogs.during(() -> answered.add(submit(body(bulkId, withdrawn(newId(),
                    MARKED_LABEL, REASON_PROMPT, prompt(COUNT, "count", "Count", MARKED_VALUE))))));

            accepted(answered.getFirst(), bulkId);
            assertThat(lines.stream().filter(line -> line.contains("templateLineIndex=0"))).hasSize(2)
                    .anyMatch(line -> line.contains("check=LINE_FIELD") && line.contains("field=resultLabel"))
                    .anyMatch(line -> line.contains("check=PROMPT_VALUE") && line.contains("field=prompts[1].value"));
            assertThat(lines).noneMatch(line -> line.contains(MARKED_LABEL) || line.contains(MARKED_VALUE));
            assertThat(counted("LINE_FIELD")).isEqualTo(labels + 1);
            assertThat(counted("PROMPT_VALUE")).isEqualTo(values + 1);
        }

        @Test
        void a_difference_with_a_guard_failing_should_refuse_with_the_guard_alone_and_still_log_the_difference() {
            final List<HttpResponse<String>> answered = new ArrayList<>();

            final List<String> lines = CapturedLogs.during(() -> answered.add(submit(body(UUID.randomUUID(),
                    withdrawn(newId(), MARKED_LABEL, REASON_PROMPT), plain(FINE, "FINE", "Synthetic fine")))));

            refused(answered.getFirst(), "TEMPLATE_INVALID", "1 FINANCIAL_RESULT resultDefinitionId");
            assertThat(lines).anyMatch(line -> line.contains("check=LINE_FIELD"));
        }

        @Test
        void a_notepad_outage_should_be_503_even_with_another_line_failing_a_guard() {
            notepadDown("WDN");

            final HttpResponse<String> response = submit(body(UUID.randomUUID(), plain(FINE, "FINE", "Synthetic fine"),
                    withdrawn()));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
            assertThat(MAPPER.readTree(response.body()).get(CODE).asString()).isEqualTo("DEPENDENCY_UNAVAILABLE");
            assertThat(batches()).isZero();
        }
    }

    @Nested
    @DisplayName("off: no consistency check and no notepad read (US3 sc 6, 9)")
    @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {SUBMIT_ENABLED, FAST_RETRIES, MODE_PROPERTY + "off"})
    class OffMode extends EveryMode {

        @Override
        String mode() {
            return "off";
        }

        @Test
        void differences_and_a_broken_link_should_be_accepted_with_no_notepad_read() {
            final UUID bulkId = UUID.randomUUID();

            accepted(submit(body(bulkId, line(newId(), List.of(newId()), WDN, "WDN", "Wrong label", "F",
                    prompt(COUNT, "count", "Count", "not a number")))), bulkId);
            assertThat(notepadReads()).isZero();
        }

        @Test
        void a_notepad_outage_should_not_affect_the_submit() {
            notepadDown("WDN");
            final UUID bulkId = UUID.randomUUID();

            accepted(submit(body(bulkId, withdrawn())), bulkId);
        }
    }
}

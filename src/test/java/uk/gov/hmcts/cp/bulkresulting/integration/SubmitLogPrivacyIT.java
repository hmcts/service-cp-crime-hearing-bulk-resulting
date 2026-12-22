package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import com.github.tomakehurst.wiremock.WireMockServer;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * No personal data in any log line of a submit (003 FR-033, FR-033a, SC-007): marker values in every
 * personal field the Common Platform answers carry (the clerk's names, a defendant's names, date of
 * birth, case URN and account number, also in an error body) and in the template's prompt value, the
 * submitter's own id, across an accepted submit, a {@code log-only} difference, a template refusal,
 * refusals before and after the telemetry reference is decided, a dependency failure and a replay. Every
 * line of every logger is read, with its MDC and its exception's messages. A withheld {@code bulkId} is
 * never logged, and no line carries a {@code bulkId} before the decision. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"bulkresulting.cp.initial-backoff=1ms", "bulkresulting.submit.enabled=true",
            "bulkresulting.template-validation.mode=log-only"})
class SubmitLogPrivacyIT {

    private static final String USER = "71717171-7171-4171-8171-717171717171";
    private static final String OTHER_USER = "72727272-7272-4272-8272-727272727272";
    private static final String COURT = "11111111-1111-4111-8111-111111111111";
    private static final String OTHER_COURT = "11111111-1111-4111-8111-999999999999";
    private static final String DAY = "2026-12-01";
    private static final String OU_CODE = "B01ZZ00";
    private static final UUID DEFENDANT = UUID.fromString("d1d1d1d1-0000-4000-8000-000000000001");
    private static final String CLERK_FIRST = "Markerclerkfirst";
    private static final String CLERK_LAST = "Markerclerklast";
    private static final String DEFENDANT_FIRST = "Markerdefendantfirst";
    private static final String DEFENDANT_LAST = "Markerdefendantlast";
    private static final String DATE_OF_BIRTH = "1901-02-03";
    private static final String URN = "MARKERURN01";
    private static final String ACCOUNT = "MARKERACC99";
    private static final String PROMPT_VALUE = "MARKER-PROMPT-VALUE";
    private static final List<String> MARKERS = List.of(CLERK_FIRST, CLERK_LAST, DEFENDANT_FIRST, DEFENDANT_LAST,
            DATE_OF_BIRTH, URN, ACCOUNT, PROMPT_VALUE, USER);
    private static final String SUMMARY = "submit completed";
    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String PROFILE = "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user";
    private static final String HEARING_PATH = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String UNIT_PATH = "/referencedata-query-api/query/api/rest/referencedata/organisation-units/";
    private static final String LISTING_PATH = "/listing-query-api/query/api/rest/listing/hearings/range-search";
    private static final String DEFINITIONS_PATH =
            "/referencedata-query-api/query/api/rest/referencedata/result-definitions";
    private static final String NOTEPAD_PATH = "/referencedata-query-api/query/api/rest/referencedata/definition";
    private static final String WDN = "22222222-2222-4222-8222-222222222222";
    private static final String NOT_BULK = "22222222-2222-4222-8222-222222222299";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient jdbcClient;

    private final HttpClient http = HttpClient.newHttpClient();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    private final CapturedLogs.MdcFixingAppender logs = new CapturedLogs.MdcFixingAppender();

    @BeforeAll
    static void startWireMock() {
        WIREMOCK.start();
    }

    @AfterAll
    static void stopWireMock() {
        WIREMOCK.stop();
    }

    @DynamicPropertySource
    static void properties(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> baseUrl(WIREMOCK));
        registry.add("authz.http.identity-url-template", () -> baseUrl(WIREMOCK) + PERMISSIONS);
    }

    @BeforeEach
    void stubAndCapture() {
        WIREMOCK.resetToDefaultMappings();
        WIREMOCK.resetRequests();
        jdbcClient.sql("DELETE FROM bulk_resulting_hearing").update();
        jdbcClient.sql("DELETE FROM bulk_resulting").update();
        WIREMOCK.stubFor(get(urlPathEqualTo(PROFILE)).willReturn(okJson("""
                {"userId": "%s", "firstName": "%s", "lastName": "%s", "email": "not-read@example.invalid"}"""
                .formatted(USER, CLERK_FIRST, CLERK_LAST))));
        WIREMOCK.stubFor(get(urlPathEqualTo(UNIT_PATH + COURT)).atPriority(1).willReturn(okJson("""
                {"id": "%s", "oucode": "%s", "oucodeL3Name": "Synthetic Magistrates' Court"}"""
                .formatted(COURT, OU_CODE))));
        stubListing("ENF", "\"" + hearing(1) + "\", \"" + hearing(2) + "\"");
        stubListing("ENF_AUTO", "");
        stubHearing(1, COURT);
        stubHearing(2, COURT);
        WIREMOCK.stubFor(get(urlPathEqualTo(DEFINITIONS_PATH)).atPriority(1).willReturn(okJson("""
                {"resultDefinitions": [{"id": "%s", "shortCode": "WDN", "label": "Withdrawn", "level": "O",
                  "category": "F", "financial": "N", "resultDefinitionGroup": "Enforcement,BulkResulting"},
                 {"id": "%s", "shortCode": "NOTB", "label": "Not bulk", "level": "O", "category": "F",
                  "financial": "N", "resultDefinitionGroup": "Enforcement"}]}""".formatted(WDN, NOT_BULK))));
        WIREMOCK.stubFor(get(urlPathEqualTo(NOTEPAD_PATH)).atPriority(1)
                .withQueryParam("originalText", equalTo("WDN")).willReturn(okJson("""
                {"resultDefinitionId": "%s", "autoPopulateBooleanResult": "33333333-3333-4333-8333-333333333333",
                 "promptChoices": [{"code": "55555555-5555-4555-8555-555555555555", "promptRef": "reason",
                   "label": "Reason", "type": "TXT"}],
                 "childResultDefinitions": []}""".formatted(WDN))));
        WIREMOCK.stubFor(get(urlPathEqualTo(NOTEPAD_PATH)).atPriority(1)
                .withQueryParam("originalText", equalTo("NOTB")).willReturn(okJson("""
                {"resultDefinitionId": "%s", "promptChoices": [], "childResultDefinitions": []}"""
                .formatted(NOT_BULK))));
        logs.start();
        root.addAppender(logs);
    }

    @AfterEach
    void release() {
        root.detachAppender(logs);
    }

    private static UUID hearing(final int n) {
        return UUID.fromString("aaaaaaaa-0000-4000-8000-%012d".formatted(n));
    }

    private static void stubListing(final String businessType, final String ids) {
        final List<String> hearings = new ArrayList<>();
        for (final String id : ids.isEmpty() ? new String[0] : ids.split(", ")) {
            hearings.add("{\"id\": " + id + ", \"hearingDays\": []}");
        }
        WIREMOCK.stubFor(get(urlPathEqualTo(LISTING_PATH)).atPriority(1)
                .withQueryParam("businessType", equalTo(businessType))
                .willReturn(okJson("{\"results\": %d, \"pageCount\": 1, \"hearings\": [%s]}"
                        .formatted(hearings.size(), String.join(",", hearings)))));
    }

    /** A hearing carrying a marker in every personal field of its defendant, which the submit does not read. */
    private static String hearingBody(final int n, final String courtCentreId) {
        return """
                {"hearing": {"id": "%s", "courtCentre": {"id": "%s"},
                  "hearingDays": [{"sittingDay": "%sT10:00:00.000Z"}],
                  "prosecutionCases": [{"id": "cccccccc-0000-4000-8000-%012d",
                    "prosecutionCaseIdentifier": {"caseURN": "%s"},
                    "defendants": [{"id": "%s", "masterDefendantId": "%s",
                      "personDefendant": {"personDetails": {"firstName": "%s", "lastName": "%s",
                        "dateOfBirth": "%s"}},
                      "accountNumber": "%s", "offences": [{"id": "eeeeeeee-0000-4000-8000-%012d"}]}]}]}}"""
                .formatted(hearing(n), courtCentreId, DAY, n, URN, n == 1 ? DEFENDANT : UUID.randomUUID(),
                        UUID.randomUUID(), DEFENDANT_FIRST, DEFENDANT_LAST, DATE_OF_BIRTH, ACCOUNT, n);
    }

    private static void stubHearing(final int n, final String courtCentreId) {
        WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(n))).atPriority(1)
                .willReturn(okJson(hearingBody(n, courtCentreId))));
    }

    private static String body(final UUID bulkId, final String courtCentreId, final String definitionId,
                               final String category) {
        return """
                {"bulkId": "%s", "courtCentreId": "%s", "hearingDate": "%s", "hearingIds": ["%s", "%s"],
                 "template": [{"lineId": "44444444-4444-4444-8444-444444444441", "childLineIds": [],
                   "resultDefinitionId": "%s", "shortCode": "WDN", "resultLabel": "Withdrawn", "level": "OFFENCE",
                   "category": "%s", "autoPopulateBooleanResult": "33333333-3333-4333-8333-333333333333",
                   "prompts": [{"id": "55555555-5555-4555-8555-555555555555", "promptRef": "reason",
                     "label": "Reason", "value": "%s"}]}]}"""
                .formatted(bulkId, courtCentreId, DAY, hearing(1), hearing(2), definitionId, category, PROMPT_VALUE);
    }

    private HttpResponse<String> submit(final String json) throws IOException, InterruptedException {
        return submitAs(USER, json);
    }

    private HttpResponse<String> submitAs(final String user, final String json) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting/batches"))
                .header("CJSCPPUID", user)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Every captured line's message, MDC values and exception messages, as one text per line. */
    private List<String> lines() {
        synchronized (logs) {
            return logs.list.stream().map(SubmitLogPrivacyIT::text).toList();
        }
    }

    private static String text(final ILoggingEvent event) {
        final StringBuilder text = new StringBuilder(event.getFormattedMessage()).append(' ')
                .append(event.getMDCPropertyMap().values());
        for (IThrowableProxy thrown = event.getThrowableProxy(); thrown != null; thrown = thrown.getCause()) {
            text.append(' ').append(thrown.getMessage());
        }
        return text.toString();
    }

    private void assertNoMarkerLogged() {
        assertThat(lines()).allSatisfy(line -> assertThat(MARKERS).noneMatch(line::contains));
    }

    private List<String> summaries() {
        return lines().stream().filter(line -> line.contains(SUMMARY)).toList();
    }

    private static Predicate<String> naming(final UUID bulkId) {
        return line -> line.contains(bulkId.toString());
    }

    @Nested
    @DisplayName("Markers in every personal field and prompt value: none logged (FR-033, SC-007)")
    class Markers {

        @Test
        void an_accepted_submit_with_a_log_only_difference_should_log_no_marker_and_one_summary() throws Exception {
            final UUID bulkId = UUID.randomUUID();

            final HttpResponse<String> response = submit(body(bulkId, COURT, WDN, "A"));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
            assertNoMarkerLogged();
            assertThat(summaries()).singleElement().satisfies(line -> assertThat(line)
                    .contains("outcome=accepted", "bulkId=" + bulkId, "courtCentreId=" + COURT, "hearingDate=" + DAY));
        }

        @Test
        void a_template_refusal_should_log_no_marker() throws Exception {
            final HttpResponse<String> response = submit(body(UUID.randomUUID(), COURT, NOT_BULK, "F"));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
            assertThat(response.body()).contains("TEMPLATE_INVALID");
            assertNoMarkerLogged();
            assertThat(summaries()).singleElement().satisfies(line ->
                    assertThat(line).contains("outcome=TEMPLATE_INVALID"));
        }

        @Test
        void a_hearing_failing_with_personal_data_in_its_error_body_should_log_no_marker() throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(2))).atPriority(1).willReturn(aResponse()
                    .withStatus(500).withHeader("Content-Type", "application/json").withBody(hearingBody(2, COURT))));

            final HttpResponse<String> response = submit(body(UUID.randomUUID(), COURT, WDN, "F"));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(502);
            assertNoMarkerLogged();
            assertThat(summaries()).singleElement().satisfies(line ->
                    assertThat(line).contains("outcome=DEPENDENCY_FAILED"));
        }

        @Test
        void a_hearing_answering_unreadably_with_personal_data_should_log_no_marker() throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(2))).atPriority(1)
                    .willReturn(okJson("{\"hearing\": " + hearingBody(2, COURT) + ", \"broken\": ")));

            final HttpResponse<String> response = submit(body(UUID.randomUUID(), COURT, WDN, "F"));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(502);
            assertNoMarkerLogged();
        }
    }

    @Nested
    @DisplayName("A withheld bulkId is never logged; none is logged before the decision (FR-033a)")
    class Reference {

        @Test
        void a_bulk_id_equal_to_the_submitter_should_never_be_logged_on_submit_or_replay() throws Exception {
            final UUID bulkId = UUID.fromString(USER);

            assertThat(submit(body(bulkId, COURT, WDN, "F")).statusCode()).isEqualTo(202);
            assertThat(submit(body(bulkId, COURT, WDN, "F")).statusCode()).isEqualTo(202);

            assertThat(lines()).noneMatch(naming(bulkId));
            assertThat(summaries()).hasSize(2).allSatisfy(line ->
                    assertThat(line).contains("outcome=accepted", "batchRef=").doesNotContain("bulkId="));
        }

        @Test
        void a_bulk_id_equal_to_a_defendant_should_never_be_logged_on_submit_or_replay() throws Exception {
            assertThat(submit(body(DEFENDANT, COURT, WDN, "A")).statusCode()).isEqualTo(202);
            assertThat(submit(body(DEFENDANT, COURT, WDN, "A")).statusCode()).isEqualTo(202);

            assertThat(lines()).noneMatch(naming(DEFENDANT));
            assertThat(summaries()).hasSize(2).allSatisfy(line -> assertThat(line).contains("batchRef="));
        }

        @Test
        void a_bulk_id_equal_to_a_defendant_reused_by_another_user_should_never_be_logged() throws Exception {
            assertThat(submit(body(DEFENDANT, COURT, WDN, "A")).statusCode()).isEqualTo(202);
            final UUID kept = jdbcClient.sql("SELECT batch_ref FROM bulk_resulting WHERE bulk_id = :b")
                    .param("b", DEFENDANT).query(UUID.class).single();

            final HttpResponse<String> reused = submitAs(OTHER_USER, body(DEFENDANT, COURT, WDN, "A"));

            assertThat(reused.statusCode()).as(reused.body()).isEqualTo(409);
            assertThat(reused.body()).contains("BULK_ID_REUSED").doesNotContain(DEFENDANT.toString());
            assertThat(lines()).noneMatch(naming(DEFENDANT));
            // One summary per submit; the reuse's names no bulkId, only the reference its batch kept.
            assertThat(summaries()).hasSize(2);
            assertThat(summaries().get(1)).contains("outcome=BULK_ID_REUSED", "batchRef=" + kept)
                    .doesNotContain("bulkId=");
            assertNoMarkerLogged();
        }

        @Test
        void a_refusal_before_the_decision_should_log_no_bulk_id() throws Exception {
            final UUID atAnotherCourt = UUID.randomUUID();
            final UUID unknownCourt = UUID.randomUUID();
            stubHearing(2, OTHER_COURT);

            assertThat(submit(body(atAnotherCourt, COURT, WDN, "F")).statusCode()).isEqualTo(400);
            assertThat(submit(body(unknownCourt, OTHER_COURT, WDN, "F")).statusCode()).isEqualTo(400);

            assertThat(lines()).noneMatch(naming(atAnotherCourt)).noneMatch(naming(unknownCourt));
            assertThat(summaries()).hasSize(2).allSatisfy(line ->
                    assertThat(line).doesNotContain("bulkId=").doesNotContain("batchRef="));
            assertNoMarkerLogged();
        }
    }
}

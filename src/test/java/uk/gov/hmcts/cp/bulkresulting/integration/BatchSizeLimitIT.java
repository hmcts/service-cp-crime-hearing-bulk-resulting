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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.cp.ReferenceDataBulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * CRA-401 AC1 at the configured limit itself: {@code POST /batches} with the service's own default batch size
 * (100, {@code BULK_MAX_BATCH_SIZE}), no override. 100 hearings are all taken and answered 202; 101 are refused
 * 400 {@code BATCH_SIZE_EXCEEDED} before any of the submit's reads: the only request made is the authorisation
 * filter's permissions check, with nothing stored in either batch table. The bulk business types' 5-minute hold
 * is moved past before each test ({@link ControlledTicker}), so a read of the rota business types would be made,
 * and seen, rather than answered from a hold the other test warmed. {@code BatchSubmitIT} pins the same refusal
 * at a configured limit of 5; this suite pins it at the limit the service ships with, as {@code GET /config}
 * publishes it. The batch tables are cleared before each test. Every fixture is synthetic.
 */
@Testcontainers
@Import(ControlledTicker.Configuration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"bulkresulting.submit.enabled=true", "bulkresulting.cp.initial-backoff=1ms"})
class BatchSizeLimitIT {

    private static final String USER = "77777777-7777-4777-8777-777777777778";
    private static final String COURT = "11111111-1111-4111-8111-111111111112";
    private static final String DAY = "2026-12-01";
    private static final String OU_CODE = "B01ZZ01";
    /** The service's default limit, as {@code GET /config} publishes it. */
    private static final int LIMIT = 100;
    private static final UUID DEFINITION = UUID.fromString("22222222-2222-4222-8222-000000000101");
    private static final String SHORT_CODE = "TB01";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(30);
    private static final String PERMISSIONS = "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String PROFILE = "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user";
    private static final String HEARING_PATH = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String UNIT_PATH = "/referencedata-query-api/query/api/rest/referencedata/organisation-units/";
    private static final String LISTING_PATH = "/listing-query-api/query/api/rest/listing/hearings/range-search";
    private static final String DEFINITIONS_PATH =
            "/referencedata-query-api/query/api/rest/referencedata/result-definitions";
    private static final String NOTEPAD_PATH = "/referencedata-query-api/query/api/rest/referencedata/definition";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private ControlledTicker ticker;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(CALL_TIMEOUT).build();

    @BeforeAll
    static void startWireMock() {
        WIREMOCK.start();
    }

    @AfterAll
    static void stopWireMock() {
        WIREMOCK.stop();
    }

    @DynamicPropertySource
    static void cpBaseUrl(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> baseUrl(WIREMOCK));
        registry.add("authz.http.identity-url-template", () -> baseUrl(WIREMOCK)
                + "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions");
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetToDefaultMappings();
        WIREMOCK.resetRequests();
        PipelineRows.clear(jdbc);
        ticker.advance(ReferenceDataBulkBusinessTypes.HOLD.plus(Duration.ofMinutes(1)));
    }

    private static UUID hearing(final int n) {
        return UUID.fromString("abababab-0000-4000-8000-%012d".formatted(n));
    }

    /** Stubs every read the submit makes for hearings 1 to {@code count}, all at the court on the day. */
    private static void stubReads(final int count) {
        WIREMOCK.stubFor(get(urlPathEqualTo(PROFILE)).atPriority(1).willReturn(okJson("""
                {"userId": "%s", "firstName": "Synthetic", "lastName": "Clerk"}""".formatted(USER))));
        WIREMOCK.stubFor(get(urlPathEqualTo(UNIT_PATH + COURT)).atPriority(1).willReturn(okJson("""
                {"id": "%s", "oucode": "%s"}""".formatted(COURT, OU_CODE))));
        final String listed = String.join(",", IntStream.rangeClosed(1, count)
                .mapToObj(n -> "{\"id\": \"" + hearing(n) + "\", \"hearingDays\": []}").toList());
        WIREMOCK.stubFor(get(urlPathEqualTo(LISTING_PATH)).atPriority(1)
                .withQueryParam("businessType", equalTo("ENF"))
                .willReturn(okJson("{\"results\": %d, \"pageCount\": 1, \"hearings\": [%s]}".formatted(count, listed))));
        WIREMOCK.stubFor(get(urlPathEqualTo(LISTING_PATH)).atPriority(1)
                .withQueryParam("businessType", equalTo("ENF_AUTO"))
                .willReturn(okJson("{\"results\": 0, \"pageCount\": 1, \"hearings\": []}")));
        for (int n = 1; n <= count; n++) {
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(n))).atPriority(1).willReturn(okJson("""
                    {"hearing": {"id": "%s", "courtCentre": {"id": "%s"},
                      "hearingDays": [{"sittingDay": "%sT10:00:00.000Z"}],
                      "prosecutionCases": [{"id": "%s", "defendants": [{"id": "%s"}]}]}}"""
                    .formatted(hearing(n), COURT, DAY, UUID.randomUUID(), UUID.randomUUID()))));
        }
        WIREMOCK.stubFor(get(urlPathEqualTo(DEFINITIONS_PATH)).atPriority(1).willReturn(okJson("""
                {"resultDefinitions": [{"id": "%s", "shortCode": "%s", "label": "Synthetic result", "level": "O",
                  "category": "F", "financial": "N", "resultDefinitionGroup": "BulkResulting"}]}"""
                .formatted(DEFINITION, SHORT_CODE))));
        WIREMOCK.stubFor(get(urlPathEqualTo(NOTEPAD_PATH)).atPriority(1)
                .withQueryParam("originalText", equalTo(SHORT_CODE)).willReturn(okJson("""
                        {"resultDefinitionId": "%s", "promptChoices": [], "childResultDefinitions": []}"""
                        .formatted(DEFINITION))));
    }

    private static String body(final UUID bulkId, final List<UUID> hearingIds) {
        final String ids = String.join(",", hearingIds.stream().map(id -> "\"" + id + "\"").toList());
        return """
                {"bulkId": "%s", "courtCentreId": "%s", "hearingDate": "%s", "hearingIds": [%s],
                 "template": [{"lineId": "44444444-4444-4444-8444-000000000101", "childLineIds": [],
                   "resultDefinitionId": "%s", "shortCode": "%s", "resultLabel": "Synthetic result",
                   "level": "OFFENCE", "category": "F", "prompts": []}],
                 "attendanceType": "IN_PERSON"}""".formatted(bulkId, COURT, DAY, ids, DEFINITION, SHORT_CODE);
    }

    private HttpResponse<String> submit(final UUID bulkId, final int count) throws IOException, InterruptedException {
        final List<UUID> hearingIds = IntStream.rangeClosed(1, count).mapToObj(BatchSizeLimitIT::hearing).toList();
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting/batches"))
                .header("CJSCPPUID", USER).header("Content-Type", "application/json").timeout(CALL_TIMEOUT)
                .POST(HttpRequest.BodyPublishers.ofString(body(bulkId, hearingIds))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private int rows(final String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Integer.class).single();
    }

    @Test
    @DisplayName("100 hearings, the default limit, are all taken and answered 202")
    void a_submit_of_100_hearings_at_the_default_limit_should_take_every_hearing() throws Exception {
        final HttpResponse<String> config = http.send(HttpRequest.newBuilder(
                        URI.create(baseUrl(port) + "/bulkresulting/config")).header("CJSCPPUID", USER)
                        .timeout(CALL_TIMEOUT).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(config.statusCode()).as(config.body()).isEqualTo(200);
        assertThat(MAPPER.readTree(config.body()).get("maxBatchSize").asInt()).as("the limit in force")
                .isEqualTo(LIMIT);
        stubReads(LIMIT);
        final UUID bulkId = UUID.randomUUID();

        final HttpResponse<String> response = submit(bulkId, LIMIT);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        final JsonNode answer = MAPPER.readTree(response.body());
        assertThat(answer.get("bulkId").asString()).isEqualTo(bulkId.toString());
        assertThat(answer.get("takenCount").asInt()).isEqualTo(LIMIT);
        assertThat(answer.get("notTakenHearingIds")).isEmpty();
        assertThat(jdbc.sql("SELECT status FROM bulk_resulting WHERE bulk_id = :b").param("b", bulkId)
                .query(String.class).list()).as("one batch stored, in progress").containsExactly("IN_PROGRESS");
        assertThat(jdbc.sql("SELECT hearing_id FROM bulk_resulting_hearing WHERE bulk_id = :b").param("b", bulkId)
                .query(UUID.class).list()).as("a row for every hearing asked for")
                .containsExactlyInAnyOrderElementsOf(IntStream.rangeClosed(1, LIMIT)
                        .mapToObj(BatchSizeLimitIT::hearing).toList());
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM bulk_resulting_hearing
                        WHERE bulk_id = :b AND status = 'PENDING' AND next_attempt_at IS NOT NULL""")
                .param("b", bulkId).query(Integer.class).single()).as("every row pending, its first attempt due")
                .isEqualTo(LIMIT);
    }

    @Test
    @DisplayName("101 hearings, one over the default limit, are refused 400 BATCH_SIZE_EXCEEDED with no read")
    void a_submit_of_101_hearings_over_the_default_limit_should_be_refused_with_no_read_and_nothing_stored()
            throws Exception {
        stubReads(LIMIT + 1);
        final UUID bulkId = UUID.randomUUID();

        final HttpResponse<String> response = submit(bulkId, LIMIT + 1);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
        assertThat(MAPPER.readTree(response.body()).get("code").asString()).isEqualTo("BATCH_SIZE_EXCEEDED");
        assertThat(WIREMOCK.getAllServeEvents()).as("no read of the submit's, only the permissions check")
                .singleElement().satisfies(served -> assertThat(served.getRequest().getMethod().getName() + " "
                        + URI.create(served.getRequest().getUrl()).getPath()).isEqualTo("GET " + PERMISSIONS));
        assertThat(rows("bulk_resulting")).as("no batch stored").isZero();
        assertThat(rows("bulk_resulting_hearing")).as("no hearing taken").isZero();
    }
}

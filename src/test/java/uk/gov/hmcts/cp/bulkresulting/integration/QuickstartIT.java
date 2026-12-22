package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.io.IOException;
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
import org.junit.jupiter.api.Test;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * 003's quickstart ({@code specs/003-batch-submit/quickstart.md}) against the committed WireMock stubs
 * in {@code docker/wiremock} alone, with the submit switched on and the template check mode at its
 * default ({@code enforce}), as {@code docker compose up -d} runs it: the refusals store nothing, the
 * accepted batch and its replay, the batch reads, the search hiding the taken hearings, the refusal of
 * a second batch for the same hearings and a reused {@code bulkId} with changed content. No stub is
 * added by the test. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"bulkresulting.cp.initial-backoff=1ms", "bulkresulting.submit.enabled=true"})
class QuickstartIT {

    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final String COURT = "11111111-1111-4111-8111-111111111111";
    private static final String FIRST = "33333333-3333-4333-8333-000000000001";
    private static final String SECOND = "33333333-3333-4333-8333-000000000002";
    private static final String UNKNOWN = "33333333-3333-4333-8333-0000000000ff";
    private static final String LABEL = "Enforcement warrant withdrawn";
    private static final String CHANGED = "Changed label";
    private static final String WDN = "WDN";
    private static final String DAY = "2026-12-01";
    private static final String CODE = "code";
    private static final String STATUS = "status";
    private static final String HEARING_IDS = "hearingIds";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient jdbcClient;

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
        registry.add("authz.http.identity-url-template", () -> baseUrl(WIREMOCK)
                + "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions");
    }

    @BeforeEach
    void clear() {
        jdbcClient.sql("DELETE FROM bulk_resulting_hearing").update();
        jdbcClient.sql("DELETE FROM bulk_resulting").update();
    }

    @Test
    void quickstart_refusals_should_answer_as_documented_and_store_nothing() throws Exception {
        final HttpResponse<String> changed = submit(UUID.randomUUID(), CHANGED, WDN, DAY);
        assertThat(changed.statusCode()).as(changed.body()).isEqualTo(400);
        assertThat(json(changed).get(CODE).asString()).isEqualTo("TEMPLATE_INVALID");
        final List<String> problems = new ArrayList<>();
        json(changed).get("templateProblems").forEach(problem -> problems.add(problem.get("lineIndex").asInt()
                + " " + problem.get("check").asString() + " " + problem.get("field").asString()));
        assertThat(problems).containsExactly("0 LINE_FIELD resultLabel");

        final HttpResponse<String> aecb = submit(UUID.randomUUID(), LABEL, "AECB", DAY);
        assertThat(aecb.statusCode()).as(aecb.body()).isEqualTo(400);
        assertThat(json(aecb).get(CODE).asString()).isEqualTo("AECB_NOT_SUPPORTED");

        final HttpResponse<String> future = submit(UUID.randomUUID(), LABEL, WDN, "2027-01-15");
        assertThat(future.statusCode()).as(future.body()).isEqualTo(400);
        assertThat(json(future).get(CODE).asString()).isEqualTo("HEARING_NOT_ON_DATE");
        assertThat(texts(json(future).get(HEARING_IDS))).containsExactlyInAnyOrder(FIRST, SECOND);

        final HttpResponse<String> unknown = send(UUID.randomUUID(), LABEL, WDN, DAY, List.of(FIRST, UNKNOWN));
        assertThat(unknown.statusCode()).as(unknown.body()).isEqualTo(400);
        assertThat(json(unknown).get(CODE).asString()).isEqualTo("HEARING_NOT_FOUND");
        assertThat(texts(json(unknown).get(HEARING_IDS))).containsExactly(UNKNOWN);

        assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting").query(Integer.class).single()).isZero();
    }

    @Test
    void quickstart_accepted_batch_should_be_replayed_read_hidden_and_guarded_as_documented() throws Exception {
        final UUID accepted = UUID.randomUUID();
        final HttpResponse<String> first = submit(accepted, LABEL, WDN, DAY);
        assertThat(first.statusCode()).as(first.body()).isEqualTo(202);
        assertThat(json(first).get("takenCount").asInt()).isEqualTo(2);
        assertThat(json(first).get("notTakenHearingIds")).isEmpty();
        final HttpResponse<String> replay = submit(accepted, LABEL, WDN, DAY);
        assertThat(replay.statusCode()).isEqualTo(202);
        assertThat(json(replay)).isEqualTo(json(first));

        final JsonNode batch = json(get("/batches/" + accepted));
        assertThat(batch.get(STATUS).asString()).isEqualTo("IN_PROGRESS");
        assertThat(batch.get("attendanceType").asString()).isEqualTo("IN_PERSON");
        assertThat(batch.get("templateValidationMode").asString()).isEqualTo("enforce");
        assertThat(texts(batch.get("resultShortCodes"))).containsExactly(WDN);
        assertThat(batch.get("takenCount").asInt()).isEqualTo(2);
        assertThat(batch.get("notTakenCount").asInt()).isZero();
        assertThat(batch.get("hearings").valueStream().toList()).hasSize(2).allSatisfy(row -> {
            assertThat(row.get(STATUS).asString()).isEqualTo("PENDING");
            assertThat(row.get("caseIds")).isNotEmpty();
            assertThat(row.has("step")).isFalse();
        });
        assertThat(batch.toString()).doesNotContain("Paid in full", "Synthetic", "Clerk");

        final JsonNode list = json(get("/batches?court=" + COURT + "&days=7"));
        assertThat(list.get("batches").valueStream().map(entry -> entry.get("bulkId").asString()))
                .contains(accepted.toString());
        final JsonNode search = json(get("/hearings?ouCode=B99ZZ99&hearingDate=" + DAY));
        assertThat(search.get("groups").valueStream().flatMap(group -> group.get("hearings").valueStream())
                .map(row -> row.get("hearingId").asString())).doesNotContain(FIRST, SECOND);
        assertThat(search.get("inFlightCount").asInt()).isGreaterThanOrEqualTo(2);

        final UUID refused = UUID.randomUUID();
        final HttpResponse<String> none = submit(refused, LABEL, WDN, DAY);
        assertThat(none.statusCode()).as(none.body()).isEqualTo(409);
        assertThat(json(none).get(CODE).asString()).isEqualTo("NO_HEARINGS_TAKEN");
        assertThat(texts(json(none).get(HEARING_IDS))).containsExactlyInAnyOrder(FIRST, SECOND);
        final HttpResponse<String> again = submit(refused, LABEL, WDN, DAY);
        assertThat(again.statusCode()).isEqualTo(409);
        assertThat(json(again)).isEqualTo(json(none));
        final JsonNode refusedBatch = json(get("/batches/" + refused));
        assertThat(refusedBatch.get(STATUS).asString()).isEqualTo("REFUSED");
        assertThat(refusedBatch.get("hearings").valueStream().toList()).hasSize(2).allSatisfy(row -> {
            assertThat(row.get(STATUS).asString()).isEqualTo("NOT_TAKEN");
            assertThat(row.get("takenByBulkId").asString()).isEqualTo(accepted.toString());
            assertThat(row.get("caseIds")).isNotEmpty();
        });

        final String before = get("/batches/" + accepted).body();
        final HttpResponse<String> reused = submit(accepted, CHANGED, WDN, DAY);
        assertThat(reused.statusCode()).as(reused.body()).isEqualTo(409);
        assertThat(json(reused).get(CODE).asString()).isEqualTo("BULK_ID_REUSED");
        assertThat(json(get("/batches/" + accepted))).isEqualTo(MAPPER.readTree(before));
    }

    private HttpResponse<String> submit(final UUID bulkId, final String label, final String shortCode,
                                        final String hearingDate) throws IOException, InterruptedException {
        return send(bulkId, label, shortCode, hearingDate, List.of(FIRST, SECOND));
    }

    /** The quickstart's {@code submit} function, with the hearing ids given. */
    private HttpResponse<String> send(final UUID bulkId, final String label, final String shortCode,
                                      final String hearingDate, final List<String> hearingIds)
            throws IOException, InterruptedException {
        final String ids = String.join(",", hearingIds.stream().map(id -> "\"" + id + "\"").toList());
        final String body = """
                {"bulkId": "%s", "courtCentreId": "%s", "hearingDate": "%s", "hearingIds": [%s],
                 "attendanceType": "IN_PERSON",
                 "template": [{"lineId": "aaaaaaaa-aaaa-4aaa-8aaa-000000000001",
                   "resultDefinitionId": "dddddddd-dddd-4ddd-8ddd-000000000001",
                   "shortCode": "%s", "resultLabel": "%s", "level": "OFFENCE", "category": "F",
                   "prompts": [{"id": "eeeeeeee-eeee-4eee-8eee-000000000001", "promptRef": "reasonForWithdrawal",
                     "label": "Reason for withdrawing warrant", "value": "Paid in full"}]}]}"""
                .formatted(bulkId, COURT, hearingDate, ids, shortCode, label);
        return HTTP.send(HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting/batches"))
                .header("CJSCPPUID", USER)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(final String path) throws IOException, InterruptedException {
        final HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(
                        URI.create(baseUrl(port) + "/bulkresulting" + path))
                .header("CJSCPPUID", USER).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path + ": " + response.body()).isEqualTo(200);
        return response;
    }

    private static JsonNode json(final HttpResponse<String> response) {
        return MAPPER.readTree(response.body());
    }

    private static List<String> texts(final JsonNode array) {
        return array.valueStream().map(JsonNode::asString).toList();
    }
}

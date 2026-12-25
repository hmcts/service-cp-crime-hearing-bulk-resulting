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
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 006 User Story 1 scenario 4 (FR-004): a hearing moved to UNCONFIRMED by the service's own move (004's
 * {@code UnconfirmedMove}, 006's bean) stays hidden from the search for any user and cannot be taken by
 * another batch, as 002 and 003 already treat UNCONFIRMED as in flight. The court, listing, reference
 * data and hearing answers are the local stack's ({@code docker/wiremock}); every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "bulkresulting.submit.enabled=true", "bulkresulting.pipeline.poll-interval=1h"})
class ReconcileSearchIT {

    private static final String SUBMITTER = PipelineRows.USER.toString();
    private static final String OTHER_USER = "77777777-7777-4777-8777-000000000606";
    private static final String COURT_CENTRE = "11111111-1111-4111-8111-111111111111";
    private static final String DAY = PipelineRows.DAY;
    /** The local stack's first and second hearings at court B99ZZ99 on the day. */
    private static final UUID HEARING = UUID.fromString("33333333-3333-4333-8333-000000000001");
    private static final UUID OTHER_HEARING = UUID.fromString("33333333-3333-4333-8333-000000000002");
    private static final String SEARCH_PATH = "/hearings?ouCode=B99ZZ99&hearingDate=" + DAY;
    private static final String NOT_TAKEN = "NOT_TAKEN";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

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
    private HearingRows rows;
    @Autowired
    private UnconfirmedMove move;

    private final HttpClient http = HttpClient.newHttpClient();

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
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
        WIREMOCK.stubFor(get(urlPathEqualTo(
                "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user")).willReturn(okJson("""
                {"userId": "%s", "firstName": "Synthetic", "lastName": "Adviser"}""".formatted(SUBMITTER))));
        WIREMOCK.stubFor(get(urlPathEqualTo("/referencedata-query-api/query/api/rest/referencedata/organisation-units/"
                + COURT_CENTRE)).atPriority(1).willReturn(okJson("""
                {"id": "%s", "oucode": "B99ZZ99"}""".formatted(COURT_CENTRE))));
        WIREMOCK.stubFor(get(urlPathEqualTo("/referencedata-query-api/query/api/rest/referencedata/result-definitions"))
                .atPriority(1).willReturn(okJson("""
                {"resultDefinitions": [{"id": "20000000-0000-4000-8000-000000000001", "shortCode": "WDN",
                  "label": "Synthetic withdrawn", "level": "O", "category": "F", "financial": "N",
                  "resultDefinitionGroup": "Enforcement,BulkResulting"}]}""")));
        WIREMOCK.stubFor(get(urlPathEqualTo(PipelineRows.DEFINITIONS_PATH)).atPriority(1)
                .withQueryParam("originalText", equalTo("WDN")).willReturn(okJson(PipelineRows.DEFINITIONS)));
    }

    private HttpResponse<String> submit(final UUID bulkId, final List<UUID> hearingIds)
            throws IOException, InterruptedException {
        final String body = """
                {"bulkId": "%s", "courtCentreId": "%s", "hearingDate": "%s", "hearingIds": [%s],
                 "template": [{"lineId": "10000000-0000-4000-8000-000000000001", "childLineIds": [],
                   "resultDefinitionId": "20000000-0000-4000-8000-000000000001", "shortCode": "WDN",
                   "resultLabel": "Synthetic withdrawn", "level": "OFFENCE", "category": "F", "prompts": []}]}"""
                .formatted(bulkId, COURT_CENTRE, DAY, String.join(", ",
                        hearingIds.stream().map(id -> "\"" + id + "\"").toList()));
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting/batches"))
                .header("CJSCPPUID", SUBMITTER).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private List<String> listedFor(final String user) throws IOException, InterruptedException {
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                        URI.create(baseUrl(port) + "/bulkresulting" + SEARCH_PATH)).header("CJSCPPUID", user).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("search as %s", user).isEqualTo(200);
        return MAPPER.readTree(response.body()).get("groups").valueStream()
                .flatMap(group -> group.get("hearings").valueStream())
                .map(row -> row.get("hearingId").asString()).toList();
    }

    private String status(final UUID bulkId, final UUID hearingId) {
        return jdbc.sql("SELECT status FROM bulk_resulting_hearing WHERE bulk_id = :b AND hearing_id = :h")
                .param("b", bulkId).param("h", hearingId).query(String.class).single();
    }

    /** Takes the hearing in a batch, brings it to a save sent and past its wait, claims it and moves it. */
    private UUID unconfirmed() throws IOException, InterruptedException {
        final UUID bulkId = UUID.randomUUID();
        final HttpResponse<String> accepted = submit(bulkId, List.of(HEARING));
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        jdbc.sql("""
                        UPDATE bulk_resulting_hearing
                           SET status = 'IN_PROGRESS', step = 'DRAFT_SENT', version_read = 0,
                               read_targets = CAST(:targets AS jsonb),
                               command_correlation_id = :id, step_started_at = now() - interval '61 seconds',
                               next_attempt_at = now() - interval '1 second'
                         WHERE bulk_id = :b AND hearing_id = :h""")
                .param("targets", PipelineRows.TARGETS).param("id", bulkId + ":" + HEARING + ":" + DAY + ":1:save")
                .param("b", bulkId).param("h", HEARING).update();
        final List<PipelineRow> claimed = rows.claim("reconcile-search-it", 1, Set.of(bulkId));
        assertThat(claimed).as("claimed with a slot").hasSize(1);
        final PipelineRow row = claimed.getFirst();
        assertThat(move.moveToUnconfirmed(row.ref(), row.rowVersion(), row.claimToken())).as("moved").isTrue();
        assertThat(status(bulkId, HEARING)).isEqualTo("UNCONFIRMED");
        return bulkId;
    }

    @Test
    @DisplayName("UNCONFIRMED stays hidden and cannot be taken")
    void an_unconfirmed_hearing_should_stay_hidden_for_any_user_and_be_not_taken_by_another_batch() throws Exception {
        assertThat(listedFor(SUBMITTER)).as("listed before the submit").contains(HEARING.toString());
        final UUID holder = unconfirmed();

        assertThat(listedFor(SUBMITTER)).as("hidden from the submitter").doesNotContain(HEARING.toString());
        assertThat(listedFor(OTHER_USER)).as("hidden from another user").doesNotContain(HEARING.toString());
        assertThat(listedFor(SUBMITTER)).as("the other hearing still listed").contains(OTHER_HEARING.toString());

        final UUID second = UUID.randomUUID();
        final HttpResponse<String> response = submit(second, List.of(HEARING, OTHER_HEARING));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        final JsonNode body = MAPPER.readTree(response.body());
        assertThat(body.get("notTakenHearingIds").valueStream().map(JsonNode::asString).toList())
                .as("not taken").containsExactly(HEARING.toString());
        assertThat(status(second, HEARING)).as("left NOT_TAKEN").isEqualTo(NOT_TAKEN);
        assertThat(jdbc.sql("""
                        SELECT taken_by_bulk_id FROM bulk_resulting_hearing WHERE bulk_id = :b AND hearing_id = :h""")
                .param("b", second).param("h", HEARING).query(UUID.class).single()).as("naming its holder")
                .isEqualTo(holder);
        assertThat(status(holder, HEARING)).as("still UNCONFIRMED in its own batch").isEqualTo("UNCONFIRMED");
    }
}

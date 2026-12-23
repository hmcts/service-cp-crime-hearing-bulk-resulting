package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * The only permission check is the submit's (003 FR-036a): {@code POST /batches} through the authorisation
 * filter, whose rule reads usersgroups' logged-in-user permissions once. Bulk authorisation is then held for
 * the accepted batch's lifetime (004 FR-018, dev team decision, 23 Dec 2026): the pipeline reads no
 * permissions of its own, and every hearing call is still made as the submitter, so hearing's own access
 * control applies and a 401 or 403 from it ends the row NOT_ELIGIBLE (NOT_PERMITTED). Runs the batch of 004's
 * quickstart against the committed WireMock stubs ({@code docker/wiremock}), the poll driven by the test.
 * Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "bulkresulting.submit.enabled=true", "bulkresulting.pipeline.dispatch=unguarded",
    "bulkresulting.pipeline.poll-interval=1h", "bulkresulting.cp.initial-backoff=1ms"})
class PipelinePermissionReadsIT {

    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final String COURT = "11111111-1111-4111-8111-111111111111";
    private static final String FIRST = "33333333-3333-4333-8333-000000000001";
    private static final String SECOND = "33333333-3333-4333-8333-000000000002";
    private static final String DAY = "2026-12-01";
    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String QUERY = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String COMMANDS = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final String SAVE_TYPE = "application/vnd.hearing.save-draft-result-v2+json";
    private static final String GET_HEARING_TYPE = "application/vnd.hearing.get.hearing+json";
    private static final String STATUS = "status";
    private static final String READ_STEP = "read";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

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
    private PipelinePoller poller;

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
    void clear() {
        WIREMOCK.resetToDefaultMappings();
        WIREMOCK.resetRequests();
        PipelineRows.clear(jdbc);
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
    }

    @Test
    @DisplayName("A batch read and saved by the pipeline reads usersgroups' permissions only for the submit")
    void pipeline_should_read_no_permissions_beyond_the_submits_own() throws Exception {
        final UUID bulkId = UUID.randomUUID();
        submitAccepted(bulkId);
        assertThat(permissionReads()).as("the submit's authorisation filter").hasSize(1);

        poller.poll();
        assertThat(rows(bulkId)).as("both hearings read")
                .allSatisfy((hearing, row) -> assertThat(row).containsEntry("step", "READ"));
        poller.poll();
        assertThat(rows(bulkId)).as("both saves sent")
                .allSatisfy((hearing, row) -> assertThat(row).containsEntry("step", "DRAFT_SENT"));

        assertThat(WIREMOCK.findAll(getRequestedFor(urlPathMatching(QUERY + ".*"))))
                .as("each hearing read as the submitter").isNotEmpty()
                .allSatisfy(request -> assertThat(request.getHeader("CJSCPPUID")).isEqualTo(USER));
        assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(COMMANDS + "/.*"))
                        .withHeader("Content-Type", equalTo(SAVE_TYPE))))
                .as("one save per hearing, each sent as the submitter").hasSize(2)
                .allSatisfy(request -> assertThat(request.getHeader("CJSCPPUID")).isEqualTo(USER));
        assertThat(permissionReads()).as("no permissions read by the pipeline").hasSize(1);
    }

    @ParameterizedTest(name = "the {0} answering {1}")
    @CsvSource({"read, 401", "read, 403", "save, 401", "save, 403"})
    @DisplayName("Hearing refusing the submitter ends the row NOT_ELIGIBLE (NOT_PERMITTED), with no permissions read")
    void hearing_refusing_the_submitter_should_end_the_row_not_permitted(final String step, final int status)
            throws Exception {
        final UUID bulkId = UUID.randomUUID();
        submitAccepted(bulkId);
        if (READ_STEP.equals(step)) {
            WIREMOCK.stubFor(get(urlPathMatching(QUERY + "[0-9a-f-]+")).withHeader("Accept", equalTo(GET_HEARING_TYPE))
                    .atPriority(1).willReturn(aResponse().withStatus(status)));
            poller.poll();
        } else {
            WIREMOCK.stubFor(post(urlPathMatching(COMMANDS + "/.*")).withHeader("Content-Type", equalTo(SAVE_TYPE))
                    .atPriority(1).willReturn(aResponse().withStatus(status)));
            poller.poll();
            poller.poll();
        }

        assertThat(rows(bulkId)).containsOnlyKeys(FIRST, SECOND)
                .allSatisfy((hearing, row) -> assertThat(row).containsEntry(STATUS, "NOT_ELIGIBLE")
                        .containsEntry("failure_code", "NOT_PERMITTED"));
        assertThat(permissionReads()).as("only the submit's authorisation filter").hasSize(1);
    }

    private List<LoggedRequest> permissionReads() {
        return WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(PERMISSIONS)));
    }

    private Map<String, Map<String, Object>> rows(final UUID bulkId) {
        final Map<String, Map<String, Object>> rows = new TreeMap<>();
        jdbc.sql("""
                        SELECT hearing_id::text AS hearing, status, coalesce(step, '') AS step, failure_code
                        FROM bulk_resulting_hearing WHERE bulk_id = :b""")
                .param("b", bulkId).query().listOfRows()
                .forEach(row -> rows.put((String) row.get("hearing"), row));
        return rows;
    }

    /** 003's quickstart submit: the two local hearings, {@code IN_PERSON}, the WDN line with its prompt. */
    private void submitAccepted(final UUID bulkId) throws IOException, InterruptedException {
        final String body = """
                {"bulkId": "%s", "courtCentreId": "%s", "hearingDate": "%s", "hearingIds": ["%s", "%s"],
                 "attendanceType": "IN_PERSON",
                 "template": [{"lineId": "aaaaaaaa-aaaa-4aaa-8aaa-000000000001",
                   "resultDefinitionId": "dddddddd-dddd-4ddd-8ddd-000000000001",
                   "shortCode": "WDN", "resultLabel": "Enforcement warrant withdrawn", "level": "OFFENCE",
                   "category": "F",
                   "prompts": [{"id": "eeeeeeee-eeee-4eee-8eee-000000000001", "promptRef": "reasonForWithdrawal",
                     "label": "Reason for withdrawing warrant", "value": "Paid in full"}]}]}"""
                .formatted(bulkId, COURT, DAY, FIRST, SECOND);
        final HttpResponse<String> accepted = HTTP.send(HttpRequest.newBuilder(
                        URI.create(baseUrl(port) + "/bulkresulting/batches"))
                .header("CJSCPPUID", USER).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
    }
}

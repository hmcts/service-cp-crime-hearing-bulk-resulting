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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
 * another batch, as 002 and 003 already treat UNCONFIRMED as in flight. User Story 3 scenarios 2 and 6
 * (FR-014, FR-020): a give-up and the other outcomes reconcile writes, as its store writes them (the slot
 * freed), are listed, labelled or hidden by 001's and 002's rules, and a NOT_SHARED hearing may be taken
 * again. The court, listing, reference data and hearing answers are the local stack's
 * ({@code docker/wiremock}); every fixture is synthetic.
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

    /**
     * Takes the hearing in a batch, then writes the outcome reconcile writes for it, its slot freed and
     * nothing in flight, as the store writes it; the batch's id.
     */
    private UUID reconciled(final String status, final String failureCode, final String step, final String check)
            throws IOException, InterruptedException {
        final UUID bulkId = UUID.randomUUID();
        final HttpResponse<String> accepted = submit(bulkId, List.of(HEARING));
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        jdbc.sql("UPDATE bulk_inflight SET bulk_id = NULL, hearing_id = NULL, taken_at = NULL WHERE hearing_id = :h")
                .param("h", HEARING).update();
        jdbc.sql("""
                        UPDATE bulk_resulting_hearing
                           SET status = :status, failure_code = CAST(:code AS text), step = :step, attempt = 1,
                               version_read = 3, read_targets = CAST(:targets AS jsonb), inflight_slot = NULL,
                               command_correlation_id = :id, next_attempt_at = NULL,
                               given_up_at = CASE WHEN CAST(:status AS text) IN ('NOT_SHARED', 'SHARED_ELSEWHERE')
                                                  THEN now() END,
                               give_up_check = CAST(:check AS text),
                               give_up_checked_at = CASE WHEN CAST(:check AS text) IS NULL THEN NULL ELSE now() END,
                               updated_at = now(), row_version = row_version + 1
                         WHERE bulk_id = :b AND hearing_id = :h""")
                .param("status", status).param("code", failureCode).param("step", step).param("check", check)
                .param("targets", PipelineRows.TARGETS).param("id", bulkId + ":" + HEARING + ":" + DAY + ":1:share")
                .param("b", bulkId).param("h", HEARING).update();
        return bulkId;
    }

    /** The hearing's row as each user's search lists it, or empty where it is hidden. */
    private Map<String, Boolean> labelsFor(final String user) throws IOException, InterruptedException {
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                        URI.create(baseUrl(port) + "/bulkresulting" + SEARCH_PATH)).header("CJSCPPUID", user).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("search as %s", user).isEqualTo(200);
        final Map<String, Boolean> labels = new HashMap<>();
        MAPPER.readTree(response.body()).get("groups").valueStream()
                .flatMap(group -> group.get("hearings").valueStream())
                .forEach(row -> labels.put(row.get("hearingId").asString(), row.get("failedToShare").asBoolean()));
        return labels;
    }

    /** Asserts the hearing is listed for the submitter and another user, with the label given. */
    private void assertListed(final boolean failedToShare) throws IOException, InterruptedException {
        for (final String user : List.of(SUBMITTER, OTHER_USER)) {
            assertThat(labelsFor(user)).as("listed for %s", user).containsEntry(HEARING.toString(), failedToShare);
        }
    }

    /** Asserts the hearing is hidden from the submitter and another user. */
    private void assertHidden() throws IOException, InterruptedException {
        for (final String user : List.of(SUBMITTER, OTHER_USER)) {
            assertThat(labelsFor(user)).as("hidden from %s", user).doesNotContainKey(HEARING.toString())
                    .containsKey(OTHER_HEARING.toString());
        }
    }

    @Test
    @DisplayName("US3 sc 2: a NOT_SHARED give-up is listed with \"Failed to share\" for any user and taken by a "
            + "new batch")
    void a_not_shared_give_up_should_be_listed_labelled_and_taken_again() throws Exception {
        reconciled("NOT_SHARED", "OUTCOME_NOT_CONFIRMED", "SHARE_SENT", "VERIFIED");

        assertListed(true);

        final UUID again = UUID.randomUUID();
        final HttpResponse<String> response = submit(again, List.of(HEARING));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(MAPPER.readTree(response.body()).get("notTakenHearingIds").valueStream().toList())
                .as("taken").isEmpty();
        assertThat(status(again, HEARING)).as("taken by the new batch").isNotEqualTo(NOT_TAKEN);
    }

    @Test
    @DisplayName("US3 sc 6: given up at its save step with a draft at version_read + 1 and no ownership record: "
            + "hidden as a draft that is not bulk's")
    void a_give_up_at_the_save_step_with_its_draft_should_be_hidden() throws Exception {
        reconciled("NOT_SHARED", "OUTCOME_NOT_CONFIRMED", "DRAFT_SENT", "UNVERIFIED");
        assertListed(true);
        WIREMOCK.stubFor(get(urlPathEqualTo("/hearing-query-api/query/api/rest/hearing/hearings/" + HEARING + "/"
                + DAY + "/draft-result")).atPriority(1).willReturn(okJson("""
                {"version": 4, "hearingId": "%s", "targets": [{"targetId": "t"}],
                 "resultLines": {"99999999-9999-4999-8999-000000000001": {}}}""".formatted(HEARING))));

        assertHidden();
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_draft_owner").query(Integer.class).single())
                .as("no ownership record").isZero();
    }

    @Test
    @DisplayName("FR-014: CONFLICT is listed with the label")
    void a_conflict_should_be_listed_labelled() throws Exception {
        reconciled("CONFLICT", null, "DRAFT_SENT", null);

        assertListed(true);
    }

    @Test
    @DisplayName("FR-014: NOT_ELIGIBLE is listed with no label")
    void a_not_eligible_row_should_be_listed_unlabelled() throws Exception {
        reconciled("NOT_ELIGIBLE", "NOT_PERMITTED", "SHARE_SENT", null);

        assertListed(false);
    }

    @Test
    @DisplayName("US3 sc 10: SHARED_ELSEWHERE (UNATTRIBUTED) is hidden, with no label")
    void an_unattributed_give_up_should_be_hidden() throws Exception {
        reconciled("SHARED_ELSEWHERE", "UNATTRIBUTED", "SHARE_SENT", null);

        assertHidden();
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

package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.TextMessage;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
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
import org.springframework.jms.config.JmsListenerEndpointRegistry;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.jms.listener.DefaultMessageListenerContainer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.events.jms.HearingOutcomeListener;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.OutcomeSource;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * The whole journey across 003, 004 and 005 (005 plan.md, Phase 9): {@code POST /batches} with submit
 * enabled; 004's poller and worker read the hearing and send the save, each defendant's attendance and
 * the share, as the submitter, against WireMock; hearing's answers published as its public events on
 * the embedded broker, each with the correlation id the command carried (taken from WireMock's
 * journal); 005 records each, and the batch rolls up. The search, with hearing's read model still
 * reporting the day unshared, lists the hearing before the submit and not after the share. Every
 * fixture is synthetic; the court, listing, reference data and progression answers are the local
 * stack's ({@code docker/wiremock}).
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "bulkresulting.submit.enabled=true", "bulkresulting.events.enabled=true", "spring.artemis.mode=embedded",
    "bulkresulting.events.sweep-interval=1h", "bulkresulting.pipeline.dispatch=unguarded",
    "bulkresulting.pipeline.poll-interval=1h", "bulkresulting.cp.initial-backoff=1ms"})
class BulkJourneyIT {

    private static final String USER = PipelineRows.USER.toString();
    private static final String COURT_CENTRE = "11111111-1111-4111-8111-111111111111";
    private static final String DAY = PipelineRows.DAY;
    /** The local stack's first hearing at court B99ZZ99 on the day, with its case, defendants and offences. */
    private static final UUID HEARING = UUID.fromString("33333333-3333-4333-8333-000000000001");
    private static final UUID CASE = UUID.fromString("44444444-4444-4444-8444-000000000001");
    private static final UUID DEFENDANT_A = UUID.fromString("55555555-5555-4555-8555-000000000001");
    private static final UUID DEFENDANT_B = UUID.fromString("55555555-5555-4555-8555-000000000011");
    private static final UUID OFFENCE_A = UUID.fromString("66666666-6666-4666-8666-000000000001");
    private static final UUID OFFENCE_B = UUID.fromString("66666666-6666-4666-8666-000000000011");
    /** The second case of the several-case journey, and what only that journey reads. */
    private static final UUID CASE_2 = UUID.fromString("44444444-4444-4444-8444-000000000002");
    private static final UUID DEFENDANT_C = UUID.fromString("55555555-5555-4555-8555-000000000021");
    /** One person on both cases: defendant B under the first and defendant C under the second share a master. */
    private static final UUID MASTER_BC = UUID.fromString("57575757-5757-4575-8575-000000000021");
    private static final UUID OFFENCE_A2 = UUID.fromString("66666666-6666-4666-8666-000000000002");
    private static final UUID OFFENCE_A3 = UUID.fromString("66666666-6666-4666-8666-000000000003");
    private static final UUID OFFENCE_C = UUID.fromString("66666666-6666-4666-8666-000000000021");
    private static final String QUERY = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String COMMANDS = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final String ATTENDANCE_TYPE = "application/vnd.hearing.update-defendant-attendance-on-hearing-day+json";
    private static final String SEARCH_PATH = "/hearings?ouCode=B99ZZ99&hearingDate=" + DAY;
    private static final Duration PATIENCE = Duration.ofSeconds(15);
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
    private ConnectionFactory connectionFactory;
    @Autowired
    private OutcomeSource outcomeSource;
    @Autowired
    private PipelinePoller poller;
    @Autowired
    private JmsListenerEndpointRegistry listeners;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(PATIENCE).build();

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
                {"userId": "%s", "firstName": "Synthetic", "lastName": "Adviser"}""".formatted(USER))));
        // The submit's court check (003 FR-007): the court centre is the local stack's court B99ZZ99.
        WIREMOCK.stubFor(get(urlPathEqualTo("/referencedata-query-api/query/api/rest/referencedata/organisation-units/"
                + COURT_CENTRE)).atPriority(1).willReturn(okJson("""
                {"id": "%s", "oucode": "B99ZZ99"}""".formatted(COURT_CENTRE))));
        WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + HEARING)).atPriority(1).willReturn(okJson("""
                {"hearing": {"id": "%s", "courtCentre": {"id": "%s"}, "hasSharedResults": false,
                  "hearingDays": [{"sittingDay": "%sT10:00:00.000Z", "hasSharedResults": false}],
                  "courtApplications": [],
                  "prosecutionCases": [{"id": "%s", "defendants": [
                    {"id": "%s", "offences": [{"id": "%s"}]},
                    {"id": "%s", "offences": [{"id": "%s"}]}]}]}}"""
                .formatted(HEARING, COURT_CENTRE, DAY, CASE, DEFENDANT_A, OFFENCE_A, DEFENDANT_B, OFFENCE_B))));
        // The submit's template step (003 FR-012 to FR-018): the WDN line's result definition on the day.
        WIREMOCK.stubFor(get(urlPathEqualTo("/referencedata-query-api/query/api/rest/referencedata/result-definitions"))
                .atPriority(1).willReturn(okJson("""
                {"resultDefinitions": [{"id": "20000000-0000-4000-8000-000000000001", "shortCode": "WDN",
                  "label": "Synthetic withdrawn", "level": "O", "category": "F", "financial": "N",
                  "resultDefinitionGroup": "Enforcement,BulkResulting"}]}""")));
        WIREMOCK.stubFor(get(urlPathEqualTo(PipelineRows.DEFINITIONS_PATH)).atPriority(1)
                .withQueryParam("originalText", equalTo("WDN")).willReturn(okJson(PipelineRows.DEFINITIONS)));
        WIREMOCK.stubFor(post(urlPathMatching(COMMANDS + "(/.*)?")).atPriority(1)
                .willReturn(aResponse().withStatus(202)));
    }

    // ---------------------------------------------------------------- the service's endpoints

    private HttpResponse<String> submit(final UUID bulkId) throws IOException, InterruptedException {
        return submit(bulkId, null);
    }

    /** The submit, with the batch's attendance type when one is given (none: the default, NOT_PRESENT). */
    private HttpResponse<String> submit(final UUID bulkId, final String attendanceType)
            throws IOException, InterruptedException {
        final String attendance = attendanceType == null ? "" : ", \"attendanceType\": \"" + attendanceType + "\"";
        final String body = """
                {"bulkId": "%s", "courtCentreId": "%s", "hearingDate": "%s", "hearingIds": ["%s"],
                 "template": [{"lineId": "10000000-0000-4000-8000-000000000001", "childLineIds": [],
                   "resultDefinitionId": "20000000-0000-4000-8000-000000000001", "shortCode": "WDN",
                   "resultLabel": "Synthetic withdrawn", "level": "OFFENCE", "category": "F", "prompts": []}]%s}"""
                .formatted(bulkId, COURT_CENTRE, DAY, HEARING, attendance);
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting/batches"))
                .header("CJSCPPUID", USER).header("Content-Type", "application/json").timeout(PATIENCE)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode search() throws IOException, InterruptedException {
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                        URI.create(baseUrl(port) + "/bulkresulting" + SEARCH_PATH)).header("CJSCPPUID", USER)
                        .timeout(PATIENCE).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("search").isEqualTo(200);
        return MAPPER.readTree(response.body());
    }

    private static List<String> listed(final JsonNode body) {
        return body.get("groups").valueStream().flatMap(group -> group.get("hearings").valueStream())
                .map(row -> row.get("hearingId").asString()).toList();
    }

    // ---------------------------------------------------------------- hearing's answers

    private void publish(final String name, final String correlation, final String payload) {
        final JmsTemplate jms = new JmsTemplate(connectionFactory);
        jms.setPubSubDomain(true);
        jms.send(HearingOutcomeListener.DESTINATION, session -> {
            final TextMessage message = session.createTextMessage("""
                    {"_metadata": {"id": "%s", "name": "%s", "correlation": {"client": "%s"}}%s}"""
                    .formatted(UUID.randomUUID(), name, correlation, payload));
            message.setStringProperty("CPPNAME", name);
            return message;
        });
    }

    private static List<LoggedRequest> commandsSent() {
        final List<LoggedRequest> sent = new ArrayList<>(
                WIREMOCK.findAll(postRequestedFor(urlPathMatching(COMMANDS + "(/.*)?"))));
        sent.sort(Comparator.comparing(LoggedRequest::getLoggedDate));
        return sent;
    }

    /** The correlation id the latest command carried, as hearing copies it onto its answers. */
    private static String lastCorrelationId() {
        return commandsSent().getLast().getHeader("CPPCLIENTCORRELATIONID");
    }

    /**
     * Waits until the outcome source is active and its shared durable subscription has a consumer on the topic,
     * so no publish can precede the subscription and be lost (as {@code OwnershipSearchJourneyIT} does).
     */
    private void subscribed() {
        await().atMost(PATIENCE).until(outcomeSource::active);
        await().atMost(PATIENCE).until(() -> listeners.getListenerContainer("hearingOutcomes")
                instanceof DefaultMessageListenerContainer container && container.isRegisteredWithDestination());
    }

    /** Waits until the inbox holds exactly {@code expected} kept events, every one of them APPLIED. */
    private void appliedAll(final int expected) {
        await().atMost(PATIENCE).until(() -> jdbc.sql(
                "SELECT count(*) = :n AND count(*) FILTER (WHERE state = 'APPLIED') = :n FROM bulk_event_inbox")
                .param("n", expected).query(Boolean.class).single());
    }

    private Map<String, Object> row(final UUID bulkId) {
        return jdbc.sql("""
                        SELECT status, step, version_read, inflight_slot, failure_code,
                               pending_defendant_id::text AS pending,
                               array_to_string(confirmed_defendant_ids, ',') AS confirmed
                        FROM bulk_resulting_hearing WHERE bulk_id = :b AND hearing_id = :h""")
                .param("b", bulkId).param("h", HEARING).query().singleRow();
    }

    private static JsonNode body(final LoggedRequest command) {
        return MAPPER.readTree(command.getBodyAsString());
    }

    /** Each result line's case, defendant, master defendant (or "-") and offence, as one string. */
    /** Each line as "resultLineId|caseId|defendantId|master or -|offenceId", so a line id stays paired with its offence. */
    private static List<String> targets(final Iterable<JsonNode> lines) {
        final List<String> targets = new ArrayList<>();
        lines.forEach(line -> targets.add(String.join("|", line.get("resultLineId").asString(),
                line.get("caseId").asString(),
                line.get("defendantId").asString(),
                line.has("masterDefendantId") ? line.get("masterDefendantId").asString() : "-",
                line.get("offenceId").asString())));
        return targets;
    }

    /** The line id the batch builds for the hearing's offence, from the template's one line. */
    private static String lineId(final UUID bulkId, final UUID offence) {
        return ResultLineIds.lineId(bulkId, HEARING, offence, 0).toString();
    }

    // ---------------------------------------------------------------- the journey

    @Test
    @DisplayName("A submitted hearing is saved, attended and shared, recorded from hearing's events, and rolls up")
    void a_submitted_hearing_should_be_saved_attended_shared_and_recorded_from_hearings_events_to_the_roll_up()
            throws Exception {
        subscribed();
        assertThat(listed(search())).as("listed before the submit").contains(HEARING.toString());
        final UUID bulkId = UUID.randomUUID();

        final HttpResponse<String> accepted = submit(bulkId);
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        assertThat(listed(search())).as("hidden while in flight").doesNotContain(HEARING.toString());

        poller.poll();
        assertThat(row(bulkId)).as("read").containsEntry("step", "READ");
        poller.poll();
        assertThat(row(bulkId)).as("save sent").containsEntry("step", "DRAFT_SENT");
        publish("public.hearing.draft-result-saved", lastCorrelationId(), ", \"hearingId\": \"%s\"".formatted(HEARING));
        appliedAll(1);
        assertThat(row(bulkId)).as("save confirmed").containsEntry("step", "DRAFT_SAVED");

        int kept = 1;
        for (final UUID defendant : List.of(DEFENDANT_A, DEFENDANT_B)) {
            poller.poll();
            assertThat(row(bulkId)).as("attendance sent").containsEntry("step", "ATTENDANCE_SENT");
            publish("public.hearing.defendant-attendance-updated", lastCorrelationId(), """
                    , "hearingId": "%s", "defendantId": "%s", "attendanceDay": {"day": "%s"}"""
                    .formatted(HEARING, defendant, DAY));
            kept++;
            appliedAll(kept);
        }
        assertThat(row(bulkId)).containsEntry("confirmed", DEFENDANT_A + "," + DEFENDANT_B);

        poller.poll();
        assertThat(row(bulkId)).as("share sent").containsEntry("step", "SHARE_SENT");
        final String share = lastCorrelationId();
        // Hearing raises the success twice for one share: once with an empty payload, once with the hearing id.
        publish("public.events.hearing.hearing-resulted-success", share, "");
        publish("public.events.hearing.hearing-resulted-success", share, ", \"hearingId\": \"%s\"".formatted(HEARING));
        appliedAll(5);
        poller.poll();

        assertThat(commandsSent()).extracting(request -> request.getHeader("CPPCLIENTCORRELATIONID"))
                .containsExactly(bulkId + ":" + HEARING + ":" + DAY + ":1:save",
                        bulkId + ":" + HEARING + ":" + DAY + ":1:att:" + DEFENDANT_A,
                        bulkId + ":" + HEARING + ":" + DAY + ":1:att:" + DEFENDANT_B,
                        bulkId + ":" + HEARING + ":" + DAY + ":1:share");
        assertThat(WIREMOCK.getAllServeEvents()).as("every CP call of the journey").isNotEmpty()
                .allSatisfy(served -> assertThat(served.getRequest().getHeader("CJSCPPUID"))
                        .as("as the submitter: %s", served.getRequest().getUrl()).isEqualTo(USER));
        assertThat(row(bulkId)).containsEntry("status", "SUCCESS").containsEntry("inflight_slot", null)
                .containsEntry("failure_code", null);
        assertThat(jdbc.sql("""
                        SELECT status || ':' || hearing_count || ':' || done_count || ':' || failed_count
                        FROM bulk_resulting WHERE bulk_id = :b""").param("b", bulkId).query(String.class).single())
                .isEqualTo("COMPLETED:1:1:0");
        final int versionRead = (Integer) row(bulkId).get("version_read");
        assertThat(jdbc.sql("""
                        SELECT hearing_day || ':' || version_written || ':' || bulk_id FROM bulk_draft_owner
                        WHERE hearing_id = :h""").param("h", HEARING).query(String.class).list())
                .as("the ownership record").containsExactly(DAY + ":" + (versionRead + 1) + ":" + bulkId);
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                .single()).as("no slot held").isZero();
        final List<String> reasons = jdbc.sql("SELECT reason FROM bulk_event_inbox ORDER BY received_at, event_id")
                .query(String.class).list();
        assertThat(reasons.subList(0, 3)).as("the save and both attendances, each applied before the next")
                .containsExactly("CHANGED", "CHANGED", "CHANGED");
        assertThat(reasons.subList(3, 5)).as("the share's two successes, published back to back")
                .containsExactlyInAnyOrder("CHANGED", "ALREADY_RECORDED");
        final JsonNode after = search();
        assertThat(listed(after)).as("gone from search, hearing's read model still unshared")
                .doesNotContain(HEARING.toString());
        assertThat(after.get("inFlightCount").asInt()).as("no longer counted in flight").isZero();
    }

    /**
     * CRA-401 AC1 across several cases and defendants: one hearing with two cases, three defendants and five
     * offences, defendant A under both cases, and defendants B and C (one under each case) sharing a master
     * defendant, as one person on two cases usually appears. After the 202 the work goes on in the background,
     * and each step waits for its confirmation: a poll before the confirmation sends nothing and leaves the row
     * on its waiting step. The save carries a line for every offence of every defendant of every case, under the
     * line ids built from the batch, the hearing and each offence; attendance is sent once for each distinct
     * defendant id, one at a time, with the batch's attendance type; the share, sent only once all three are
     * confirmed, carries the same lines under the same ids; every call is made as the submitter.
     */
    @Test
    @DisplayName("A hearing of two cases and three defendants is saved, attended per defendant and shared, "
            + "as the submitter")
    void a_hearing_of_several_cases_and_defendants_should_be_resulted_on_every_offence_attended_per_defendant_and_shared()
            throws Exception {
        subscribed();
        // Replaces reset()'s one-case hearing: at equal priority WireMock answers with the stub added last.
        WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + HEARING)).atPriority(1).willReturn(okJson("""
                {"hearing": {"id": "%s", "courtCentre": {"id": "%s"}, "hasSharedResults": false,
                  "hearingDays": [{"sittingDay": "%sT10:00:00.000Z", "hasSharedResults": false}],
                  "courtApplications": [],
                  "prosecutionCases": [
                    {"id": "%s", "defendants": [
                      {"id": "%s", "offences": [{"id": "%s"}, {"id": "%s"}]},
                      {"id": "%s", "masterDefendantId": "%s", "offences": [{"id": "%s"}]}]},
                    {"id": "%s", "defendants": [
                      {"id": "%s", "offences": [{"id": "%s"}]},
                      {"id": "%s", "masterDefendantId": "%s", "offences": [{"id": "%s"}]}]}]}}"""
                .formatted(HEARING, COURT_CENTRE, DAY, CASE, DEFENDANT_A, OFFENCE_A, OFFENCE_A2, DEFENDANT_B,
                        MASTER_BC, OFFENCE_B, CASE_2, DEFENDANT_A, OFFENCE_A3, DEFENDANT_C, MASTER_BC, OFFENCE_C))));
        final UUID bulkId = UUID.randomUUID();

        final HttpResponse<String> accepted = submit(bulkId, "BY_VIDEO");
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        assertThat(commandsSent()).as("nothing sent before the background work runs").isEmpty();

        poller.poll();
        poller.poll();
        assertThat(row(bulkId)).as("save sent").containsEntry("step", "DRAFT_SENT");
        poller.poll();
        assertThat(commandsSent()).as("nothing more sent while the save waits").hasSize(1);
        assertThat(row(bulkId)).as("still waiting for the save").containsEntry("step", "DRAFT_SENT");
        publish("public.hearing.draft-result-saved", lastCorrelationId(), ", \"hearingId\": \"%s\"".formatted(HEARING));
        appliedAll(1);
        assertThat(row(bulkId)).as("save confirmed").containsEntry("step", "DRAFT_SAVED");

        int kept = 1;
        for (final UUID defendant : List.of(DEFENDANT_A, DEFENDANT_B, DEFENDANT_C)) {
            poller.poll();
            assertThat(row(bulkId)).as("attendance sent").containsEntry("step", "ATTENDANCE_SENT")
                    .containsEntry("pending", defendant.toString());
            assertThat(lastCorrelationId()).as("one defendant at a time").endsWith(":att:" + defendant);
            final int sentSoFar = commandsSent().size();
            poller.poll();
            assertThat(commandsSent()).as("nothing more sent while the attendance waits").hasSize(sentSoFar);
            assertThat(row(bulkId)).as("still waiting for this defendant").containsEntry("step", "ATTENDANCE_SENT")
                    .containsEntry("pending", defendant.toString());
            publish("public.hearing.defendant-attendance-updated", lastCorrelationId(), """
                    , "hearingId": "%s", "defendantId": "%s", "attendanceDay": {"day": "%s"}"""
                    .formatted(HEARING, defendant, DAY));
            kept++;
            appliedAll(kept);
        }
        assertThat(row(bulkId)).containsEntry("confirmed", DEFENDANT_A + "," + DEFENDANT_B + "," + DEFENDANT_C);

        poller.poll();
        assertThat(row(bulkId)).as("share sent").containsEntry("step", "SHARE_SENT");
        final String share = lastCorrelationId();
        poller.poll();
        assertThat(commandsSent()).as("nothing more sent while the share waits").hasSize(5);
        assertThat(row(bulkId)).as("still waiting for the share").containsEntry("step", "SHARE_SENT");
        publish("public.events.hearing.hearing-resulted-success", share, ", \"hearingId\": \"%s\"".formatted(HEARING));
        appliedAll(kept + 1);
        poller.poll();

        final List<LoggedRequest> sent = commandsSent();
        assertThat(sent).extracting(request -> request.getHeader("CPPCLIENTCORRELATIONID"))
                .containsExactly(bulkId + ":" + HEARING + ":" + DAY + ":1:save",
                        bulkId + ":" + HEARING + ":" + DAY + ":1:att:" + DEFENDANT_A,
                        bulkId + ":" + HEARING + ":" + DAY + ":1:att:" + DEFENDANT_B,
                        bulkId + ":" + HEARING + ":" + DAY + ":1:att:" + DEFENDANT_C,
                        bulkId + ":" + HEARING + ":" + DAY + ":1:share");
        final String dayPath = COMMANDS + "/" + HEARING + "/" + DAY;
        assertThat(sent).extracting(request -> request.getMethod().getName() + " " + URI.create(request.getUrl()).getPath()
                        + " " + request.getHeader("Content-Type")).as("each command's path and vendor media type")
                .containsExactly("POST " + dayPath + " application/vnd.hearing.save-draft-result-v2+json",
                        "POST " + COMMANDS + " " + ATTENDANCE_TYPE,
                        "POST " + COMMANDS + " " + ATTENDANCE_TYPE,
                        "POST " + COMMANDS + " " + ATTENDANCE_TYPE,
                        "POST " + dayPath + " application/vnd.hearing.shared-results+json");
        final List<UUID> attended = List.of(DEFENDANT_A, DEFENDANT_B, DEFENDANT_C);
        for (int i = 0; i < attended.size(); i++) {
            assertThat(body(sent.get(i + 1))).as("the attendance for defendant %d, in full", i + 1)
                    .isEqualTo(MAPPER.readTree("""
                            {"hearingId": "%s", "defendantId": "%s",
                             "attendanceDay": {"day": "%s", "attendanceType": "BY_VIDEO"}}"""
                            .formatted(HEARING, attended.get(i), DAY)));
        }
        final List<String> everyOffence = List.of(
                lineId(bulkId, OFFENCE_A) + "|" + CASE + "|" + DEFENDANT_A + "|-|" + OFFENCE_A,
                lineId(bulkId, OFFENCE_A2) + "|" + CASE + "|" + DEFENDANT_A + "|-|" + OFFENCE_A2,
                lineId(bulkId, OFFENCE_B) + "|" + CASE + "|" + DEFENDANT_B + "|" + MASTER_BC + "|" + OFFENCE_B,
                lineId(bulkId, OFFENCE_A3) + "|" + CASE_2 + "|" + DEFENDANT_A + "|-|" + OFFENCE_A3,
                lineId(bulkId, OFFENCE_C) + "|" + CASE_2 + "|" + DEFENDANT_C + "|" + MASTER_BC + "|" + OFFENCE_C);
        final List<String> lineIds = List.of(OFFENCE_A, OFFENCE_A2, OFFENCE_B, OFFENCE_A3, OFFENCE_C).stream()
                .map(offence -> lineId(bulkId, offence)).toList();
        final JsonNode saveLines = body(sent.getFirst()).get("resultLines");
        assertThat(saveLines.propertyNames()).as("the save's lines, keyed by the batch's line ids")
                .containsExactlyInAnyOrderElementsOf(lineIds);
        final List<JsonNode> saved = new ArrayList<>();
        saveLines.properties().forEach(entry -> {
            assertThat(entry.getValue().get("resultLineId").asString()).as("keyed by its own id")
                    .isEqualTo(entry.getKey());
            saved.add(entry.getValue());
        });
        assertThat(targets(saved)).as("the save: a line for every offence of every defendant of every case, each "
                        + "under its own offence's line id")
                .containsExactlyInAnyOrderElementsOf(everyOffence);
        final List<JsonNode> shared = new ArrayList<>();
        body(sent.getLast()).get("resultLines").forEach(shared::add);
        assertThat(shared).extracting(line -> line.get("resultLineId").asString()).as("the share: the save's line ids")
                .containsExactlyInAnyOrderElementsOf(lineIds);
        assertThat(targets(shared)).as("the share: the same lines under the same ids").containsExactlyInAnyOrderElementsOf(everyOffence);
        assertThat(WIREMOCK.getAllServeEvents()).as("every CP call of the journey").isNotEmpty()
                .allSatisfy(served -> assertThat(served.getRequest().getHeader("CJSCPPUID"))
                        .as("as the submitter: %s", served.getRequest().getUrl()).isEqualTo(USER));
        assertThat(row(bulkId)).containsEntry("status", "SUCCESS").containsEntry("inflight_slot", null)
                .containsEntry("failure_code", null);
        assertThat(jdbc.sql("""
                        SELECT status || ':' || hearing_count || ':' || done_count || ':' || failed_count
                        FROM bulk_resulting WHERE bulk_id = :b""").param("b", bulkId).query(String.class).single())
                .isEqualTo("COMPLETED:1:1:0");
    }
}

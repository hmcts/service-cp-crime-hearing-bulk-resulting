package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D1;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D2;

import com.github.tomakehurst.wiremock.WireMockServer;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.TextMessage;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeRules;
import uk.gov.hmcts.cp.bulkresulting.events.jms.HearingOutcomeListener;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.OutcomeSource;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * The ownership record from its one writer to the search that reads it: 005's outcome listener,
 * through an embedded broker, applies hearing's draft-saved correlated to the save bulk sent and
 * writes {@code bulk_draft_owner}; the production search, over production's ownership reader, then
 * lists the hearing (labelled when its latest attempt failed). A draft-saved that is not correlated
 * to bulk's save writes nothing, so the draft still hides the hearing (fail closed). Rows are
 * written as 004 and 006 write them (004's row contract). Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"bulkresulting.events.enabled=true", "spring.artemis.mode=embedded",
            "bulkresulting.events.sweep-interval=1h", "bulkresulting.cp.initial-backoff=1ms"})
class OwnershipSearchJourneyIT {

    private static final String SAVED = "public.hearing.draft-result-saved";
    private static final String MANAGE = "public.hearing.manage-results-failed";
    private static final String USER_A = PipelineRows.USER.toString();
    private static final String USER_B = "88888888-8888-4888-8888-888888888888";
    private static final String SEARCH_PATH = "/hearings?ouCode=B99ZZ99&hearingDate=" + PipelineRows.DAY;
    private static final Duration PATIENCE = Duration.ofSeconds(10);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    /** The version the row read; bulk's save writes the next one. */
    private static final int VERSION_READ = 3;
    private static final int BULKS_VERSION = VERSION_READ + 1;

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
    private JmsListenerEndpointRegistry listeners;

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
        PipelineRows.batch(jdbc, "NOT_PRESENT");
        subscribed();
    }

    /**
     * Waits until the outcome source is active and its shared durable subscription has a consumer on the
     * topic, so no publish on a fresh broker can precede the subscription and be lost.
     */
    private void subscribed() {
        await().atMost(PATIENCE).until(outcomeSource::active);
        await().atMost(PATIENCE).until(() -> listeners.getListenerContainer("hearingOutcomes")
                instanceof DefaultMessageListenerContainer container && container.isRegisteredWithDestination());
    }

    @Test
    void a_confirmed_save_whose_share_then_failed_should_be_listed_labelled_for_both_users_until_a_newer_draft()
            throws Exception {
        final UUID hearing = hearing(2);
        waitingOnSave(hearing, "IN_PROGRESS");
        draft(hearing, BULKS_VERSION);

        final UUID saved = UUID.randomUUID();
        publish(saved, SAVED, PipelineRows.saveId(hearing), hearing);
        applied(saved, 1);

        assertThat(owner(hearing)).as("written by 005 from the correlated draft-saved")
                .containsExactly(Map.of("version_written", BULKS_VERSION, "bulk_id", PipelineRows.BULK));
        assertThat(label(search(USER_A), hearing)).as("in flight, so hidden").isEmpty();

        shareSent(hearing);
        final UUID failed = UUID.randomUUID();
        publishShareRejected(failed, hearing);
        applied(failed, 2);
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "TECHNICAL_FAILURE");

        for (final String user : List.of(USER_A, USER_B)) {
            assertThat(label(search(user), hearing)).as("listed for " + user + ", labelled").contains(true);
        }

        draft(hearing, BULKS_VERSION + 1);

        for (final String user : List.of(USER_A, USER_B)) {
            assertThat(label(search(user), hearing)).as("a clerk's newer draft hides it from " + user).isEmpty();
        }
        assertThat(owner(hearing)).as("the search writes nothing")
                .containsExactly(Map.of("version_written", BULKS_VERSION, "bulk_id", PipelineRows.BULK));
    }

    @Test
    void bulks_recorded_draft_with_a_later_batchs_not_eligible_outcome_should_be_listed_unlabelled() throws Exception {
        final UUID hearing = hearing(3);
        waitingOnSave(hearing, "IN_PROGRESS");
        draft(hearing, BULKS_VERSION);
        final UUID saved = UUID.randomUUID();
        publish(saved, SAVED, PipelineRows.saveId(hearing), hearing);
        applied(saved, 1);
        shareSent(hearing);
        final UUID failed = UUID.randomUUID();
        publishShareRejected(failed, hearing);
        applied(failed, 2);

        laterBatchNotEligible(hearing);

        assertThat(label(search(USER_A), hearing)).as("listed, the latest attempt not a failure").contains(false);
    }

    @Test
    void a_draft_saved_not_correlated_to_bulks_save_should_leave_the_hearing_hidden_until_attempt_ones_arrives()
            throws Exception {
        final UUID hearing = hearing(9);
        final UUID control = hearing(8);
        waitingOnSave(hearing, "NOT_SHARED");
        waitingOnSave(control, "IN_PROGRESS");
        draft(hearing, BULKS_VERSION);

        publish(UUID.randomUUID(), SAVED, "ui-session-1", hearing);
        publish(UUID.randomUUID(), SAVED, UUID.randomUUID() + ":" + hearing + ":" + PipelineRows.DAY + ":1:save",
                hearing);
        final UUID otherSave = UUID.randomUUID();
        publish(otherSave, SAVED, PipelineRows.BULK + ":" + hearing + ":" + PipelineRows.DAY + ":2:save", hearing);
        await().atMost(PATIENCE).until(() -> "APPLIED".equals(state(otherSave)));
        assertThat(reason(otherSave)).as("this batch's row, a save id it never sent: judged, nothing recorded")
                .isEqualTo(OutcomeRules.ROW_FINAL);
        final UUID controlSaved = UUID.randomUUID();
        publish(controlSaved, SAVED, PipelineRows.saveId(control), control);
        applied(controlSaved, 2);

        assertThat(owner(hearing)).as("nothing recorded without the correlated draft-saved").isEmpty();
        for (final String user : List.of(USER_A, USER_B)) {
            assertThat(label(search(user), hearing)).as("hidden from " + user + " (fail closed)").isEmpty();
        }

        final UUID late = UUID.randomUUID();
        publish(late, SAVED, PipelineRows.saveId(hearing), hearing);
        await().atMost(PATIENCE).until(() -> "APPLIED".equals(state(late)));

        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "NOT_SHARED");
        assertThat(owner(hearing)).as("attempt 1's late draft-saved records ownership")
                .containsExactly(Map.of("version_written", BULKS_VERSION, "bulk_id", PipelineRows.BULK));
        for (final String user : List.of(USER_A, USER_B)) {
            assertThat(label(search(user), hearing)).as("listed for " + user + ", labelled").contains(true);
        }
    }

    /** A row waiting on its save, as 004 records it at the save's (b). */
    private void waitingOnSave(final UUID hearing, final String status) {
        PipelineRows.row(jdbc, hearing, status, "DRAFT_SENT", "command_correlation_id = '"
                + PipelineRows.saveId(hearing) + "', version_read = " + VERSION_READ + ", attempts = 2, "
                + "step_started_at = now() - interval '20 seconds', failure_detail = 'step=save', "
                + ("NOT_SHARED".equals(status) ? "failure_code = 'OUTCOME_NOT_CONFIRMED', next_attempt_at = NULL"
                        : "next_attempt_at = now() + interval '1 minute'"));
    }

    /** The share sent after both attendances were confirmed, as 004 records it at the share's (b). */
    private void shareSent(final UUID hearing) {
        final String share = PipelineRows.shareId(hearing);
        jdbc.sql("UPDATE bulk_resulting_hearing SET step = 'SHARE_SENT', command_correlation_id = '" + share
                + "', share_correlation_ids = ARRAY['" + share + "'], confirmed_defendant_ids = '{" + D1 + "," + D2
                + "}', attempts = 1, step_started_at = now(), next_attempt_at = now() + interval '1 minute', "
                + "row_version = row_version + 1 WHERE hearing_id = :h").param("h", hearing).update();
    }

    /** A later batch, as 003 writes it, whose row for the hearing is NOT_ELIGIBLE. */
    private void laterBatchNotEligible(final UUID hearing) {
        final UUID later = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode, created_at)
                        SELECT :b, created_by, 'hash-2', court_centre_id, hearing_day, hearing_date, template,
                               attendance_type, court_clerk, 'IN_PROGRESS', 1, 'enforce',
                               created_at + interval '1 second'
                        FROM bulk_resulting WHERE bulk_id = :first""")
                .param("b", later).param("first", PipelineRows.BULK).update();
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, failure_code)
                        VALUES (:b, :h, 'NOT_ELIGIBLE', 'READ', 1, 'HEARING_LOCKED')""")
                .param("b", later).param("h", hearing).update();
    }

    private void publish(final UUID eventId, final String name, final String correlation, final UUID hearing) {
        publish(eventId, name, correlation, hearing, "");
    }

    private void publish(final UUID eventId, final String name, final String correlation, final UUID hearing,
                         final String more) {
        final JmsTemplate jms = new JmsTemplate(connectionFactory);
        jms.setPubSubDomain(true);
        jms.send(HearingOutcomeListener.DESTINATION, session -> {
            final TextMessage message = session.createTextMessage("""
                    {"_metadata": {"id": "%s", "name": "%s", "correlation": {"client": "%s"}}, "hearingId": "%s"%s}"""
                    .formatted(eventId, name, correlation, hearing, more));
            message.setStringProperty("CPPNAME", name);
            return message;
        });
    }

    /** Hearing's rejection of bulk's share with a type and code the service does not recognise. */
    private void publishShareRejected(final UUID eventId, final UUID hearing) {
        publish(eventId, MANAGE, PipelineRows.shareId(hearing), hearing, ", \"error\": {\"type\": \"STATE\", "
                + "\"code\": \"999\", \"reason\": \"Synthetic free text\"}, \"info\": {\"hearingDay\": \""
                + PipelineRows.DAY + "\", \"lastUpdatedVersion\": " + BULKS_VERSION + "}");
    }

    private void applied(final UUID eventId, final int kept) {
        await().atMost(PATIENCE).until(() -> keptCount() == kept && "APPLIED".equals(state(eventId)));
        assertThat(jdbc.sql("SELECT reason FROM bulk_event_inbox WHERE event_id = :e").param("e", eventId)
                .query(String.class).single()).isEqualTo("CHANGED");
    }

    private String reason(final UUID eventId) {
        return jdbc.sql("SELECT reason FROM bulk_event_inbox WHERE event_id = :e").param("e", eventId)
                .query(String.class).single();
    }

    private String state(final UUID eventId) {
        return jdbc.sql("SELECT state FROM bulk_event_inbox WHERE event_id = :e").param("e", eventId)
                .query(String.class).optional().orElse(null);
    }

    private int keptCount() {
        return jdbc.sql("SELECT count(*) FROM bulk_event_inbox").query(Integer.class).single();
    }

    private List<Map<String, Object>> owner(final UUID hearing) {
        return jdbc.sql("""
                        SELECT version_written, bulk_id FROM bulk_draft_owner
                        WHERE hearing_id = :h AND hearing_day = DATE '2026-12-01'""")
                .param("h", hearing).query().listOfRows();
    }

    private static void draft(final UUID hearing, final int version) {
        WIREMOCK.stubFor(get(urlPathEqualTo("/hearing-query-api/query/api/rest/hearing/hearings/" + hearing + "/"
                + PipelineRows.DAY + "/draft-result")).atPriority(1)
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody("{\"version\":" + version + ",\"hearingId\":\"" + hearing
                                + "\",\"resultLines\":{\"99999999-9999-4999-8999-000000000001\":{}}}")));
    }

    private JsonNode search(final String user) throws IOException, InterruptedException {
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                        URI.create(baseUrl(port) + "/bulkresulting" + SEARCH_PATH))
                .header("CJSCPPUID", user).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return MAPPER.readTree(response.body());
    }

    /** The hearing's label when it is listed; empty when it is hidden. */
    private static Optional<Boolean> label(final JsonNode body, final UUID hearing) {
        return body.get("groups").valueStream().flatMap(group -> group.get("hearings").valueStream())
                .filter(row -> hearing.toString().equals(row.get("hearingId").asString()))
                .findFirst().map(row -> row.get("failedToShare").asBoolean());
    }

    private static UUID hearing(final int number) {
        return UUID.fromString(String.format("33333333-3333-4333-8333-%012d", number));
    }
}

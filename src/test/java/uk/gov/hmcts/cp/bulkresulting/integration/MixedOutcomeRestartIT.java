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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.TextMessage;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jms.config.JmsListenerEndpointRegistry;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.jms.listener.DefaultMessageListenerContainer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.events.jms.HearingOutcomeListener;
import uk.gov.hmcts.cp.bulkresulting.pipeline.AttendanceCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CallResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SaveCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SendWindow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingCommands;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.OutcomeSource;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.scheduling.ReconcileScheduler;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineInvariants;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * The joint journey across 003 to 006 (004 plan.md, Testing; 006 contracts/slice-seams.md; quickstart.md, Restart
 * path): three hearings through the real {@code POST /batches} with dispatch {@code on}, 004's poller and worker
 * sending each command as the submitter, 005's listener applying hearing's answers from the embedded broker, 006's
 * expired-wait pair moving a silent row to UNCONFIRMED and 006's runs settling it, and 002's search reading the
 * ownership record. A is saved, attended and shared, and its instance stops after the share is sent and before its
 * result is recorded (a test-only wrapper of the commands bean, throwing once the share has been sent); its claim
 * expires, the next poll finds the wait passed and 006 moves it to UNCONFIRMED; hearing's share success arrives
 * after that and makes it SUCCESS. B's share is answered results-validation-failed: VALIDATION_FAILED, listed with
 * "Failed to share" through its recorded draft version. C's share is answered STATE "207" while hearing's share
 * result shows no line: 005 parks it, and the run at its deadline gives it up as SHARED_ELSEWHERE (UNATTRIBUTED),
 * hidden with no label. The batch ends PARTIAL, two done and one failed, every slot released, no row in flight and
 * {@link PipelineInvariants} at rest. Repeated with C's day showing only another clerk's partial share and no 207: C
 * goes UNCONFIRMED at its wait and is given up NOT_SHARED, the batch still PARTIAL. 004 plan.md's
 * {@code ExpiredWaitWiringIT} case not in {@code ExpiredWaitIT}: a lost move leaves the row's claim to expire and
 * the row is moved on its next claim. The event wait is 6 s here (the send window is 5 s). 007's beans are not in
 * this suite, so its {@code hearing_not_shared} record is not asserted. Every fixture is synthetic; the court,
 * listing, reference data and progression answers are the local stack's ({@code docker/wiremock}).
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "bulkresulting.submit.enabled=true", "bulkresulting.events.enabled=true", "spring.artemis.mode=embedded",
    "bulkresulting.events.sweep-interval=1h", "bulkresulting.pipeline.dispatch=on",
    "bulkresulting.pipeline.poll-interval=1h", "bulkresulting.cp.initial-backoff=1ms",
    "bulkresulting.pipeline.event-wait=6s"})
@Import(MixedOutcomeRestartIT.StoppingCommandsConfiguration.class)
@DisplayName("Mixed outcomes and a restart across 003 to 006")
class MixedOutcomeRestartIT {

    private static final String USER = PipelineRows.USER.toString();
    private static final String OTHER_USER = "77777777-7777-4777-8777-000000000a53";
    private static final UUID CLERK = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-000000000a53");
    private static final String COURT_CENTRE = "11111111-1111-4111-8111-111111111111";
    private static final String DAY = PipelineRows.DAY;
    /** The local stack's hearings 1 to 3 at court B99ZZ99 on the day. */
    private static final UUID A = UUID.fromString("33333333-3333-4333-8333-000000000001");
    private static final UUID B = UUID.fromString("33333333-3333-4333-8333-000000000003");
    private static final UUID C = UUID.fromString("33333333-3333-4333-8333-000000000002");
    private static final UUID A_DEFENDANT_1 = UUID.fromString("55555555-5555-4555-8555-000000000001");
    private static final UUID A_DEFENDANT_2 = UUID.fromString("55555555-5555-4555-8555-000000000011");
    private static final UUID B_DEFENDANT = UUID.fromString("55555555-5555-4555-8555-000000000003");
    private static final UUID C_DEFENDANT = UUID.fromString("55555555-5555-4555-8555-000000000002");
    private static final UUID C_OFFENCE_1 = UUID.fromString("66666666-6666-4666-8666-000000000002");
    private static final UUID C_OFFENCE_2 = UUID.fromString("66666666-6666-4666-8666-000000000021");
    private static final String QUERY = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String COMMANDS = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final String SEARCH_PATH = "/hearings?ouCode=B99ZZ99&hearingDate=" + DAY;
    private static final String DRAFT_SAVED = "public.hearing.draft-result-saved";
    private static final String ATTENDANCE_UPDATED = "public.hearing.defendant-attendance-updated";
    private static final String SUCCESS = "public.events.hearing.hearing-resulted-success";
    private static final String VALIDATION = "public.hearing.results-validation-failed";
    private static final String MANAGE = "public.hearing.manage-results-failed";
    private static final String STATUS = "status";
    private static final String STEP = "step";
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final String UNCONFIRMED = "UNCONFIRMED";
    private static final Duration PATIENCE = Duration.ofSeconds(30);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    /** The hearing whose instance stops once its share has been sent, or null. */
    private static final AtomicReference<UUID> STOP_AFTER_SHARE = new AtomicReference<>();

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
    private ReconcileScheduler reconcileScheduler;
    @Autowired
    private JmsListenerEndpointRegistry listeners;
    @Autowired
    private HearingRows rows;
    @Autowired
    private UnconfirmedMove move;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(PATIENCE).build();
    private int kept;

    /** An instance stopping once its share has been sent: thrown out of its run, so nothing after the send happens. */
    private static final class InstanceStopped extends RuntimeException {

        private static final long serialVersionUID = 1L;

        InstanceStopped() {
            super("The instance stopped after the send", null, false, false);
        }
    }

    /** The service's commands, stopping the instance once the share of the hearing named has been sent. */
    private record StoppingCommands(HearingCommands delegate) implements HearingCommands {

        @Override
        public CallResult attendance(final AttendanceCommand command, final SendWindow window) {
            return delegate.attendance(command, window);
        }

        @Override
        public CallResult share(final ShareCommand command, final SendWindow window) {
            final CallResult sent = delegate.share(command, window);
            final UUID stopping = STOP_AFTER_SHARE.get();
            if (command.hearingId().equals(stopping) && STOP_AFTER_SHARE.compareAndSet(stopping, null)) {
                throw new InstanceStopped();
            }
            return sent;
        }

        @Override
        public CallResult save(final SaveCommand command, final SendWindow window) {
            return delegate.save(command, window);
        }
    }

    /** Test only: wraps the service's commands bean, so a run can stop after a send. */
    @TestConfiguration(proxyBeanMethods = false)
    static class StoppingCommandsConfiguration {

        @Bean
        static BeanPostProcessor stoppingCommands() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(final Object bean, final String beanName) {
                    return bean instanceof HearingCommands commands && "hearingCommands".equals(beanName)
                            ? new StoppingCommands(commands) : bean;
                }
            };
        }
    }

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
        STOP_AFTER_SHARE.set(null);
        kept = 0;
        PipelineRows.clear(jdbc);
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
        jdbc.sql("DELETE FROM bulk_job_lock").update();
        WIREMOCK.stubFor(get(urlPathEqualTo(
                "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user")).willReturn(okJson("""
                {"userId": "%s", "firstName": "Synthetic", "lastName": "Adviser"}""".formatted(USER))));
        WIREMOCK.stubFor(get(urlPathEqualTo("/referencedata-query-api/query/api/rest/referencedata/organisation-units/"
                + COURT_CENTRE)).atPriority(1).willReturn(okJson("""
                {"id": "%s", "oucode": "B99ZZ99"}""".formatted(COURT_CENTRE))));
        hearing(A, """
                {"id": "44444444-4444-4444-8444-000000000001", "defendants": [
                  {"id": "%s", "offences": [{"id": "66666666-6666-4666-8666-000000000001"}]},
                  {"id": "%s", "offences": [{"id": "66666666-6666-4666-8666-000000000011"}]}]}"""
                .formatted(A_DEFENDANT_1, A_DEFENDANT_2));
        hearing(B, """
                {"id": "44444444-4444-4444-8444-000000000003", "defendants": [
                  {"id": "%s", "offences": [{"id": "66666666-6666-4666-8666-000000000003"}]}]}"""
                .formatted(B_DEFENDANT));
        hearing(C, """
                {"id": "44444444-4444-4444-8444-000000000002", "defendants": [
                  {"id": "%s", "offences": [{"id": "%s"}, {"id": "%s"}]}]}"""
                .formatted(C_DEFENDANT, C_OFFENCE_1, C_OFFENCE_2));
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

    /** Hearing's record of the hearing at the court on the day, its one case as given, nothing shared. */
    private static void hearing(final UUID hearing, final String prosecutionCase) {
        WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + hearing)).atPriority(1).willReturn(okJson("""
                {"hearing": {"id": "%s", "courtCentre": {"id": "%s"}, "hasSharedResults": false,
                  "hearingDays": [{"sittingDay": "%sT10:00:00.000Z", "hasSharedResults": false}],
                  "courtApplications": [], "prosecutionCases": [%s]}}"""
                .formatted(hearing, COURT_CENTRE, DAY, prosecutionCase))));
    }

    // ---------------------------------------------------------------- the service's endpoints

    private HttpResponse<String> submit(final UUID bulkId, final List<UUID> hearings)
            throws IOException, InterruptedException {
        final String body = """
                {"bulkId": "%s", "courtCentreId": "%s", "hearingDate": "%s", "hearingIds": [%s],
                 "template": [{"lineId": "10000000-0000-4000-8000-000000000001", "childLineIds": [],
                   "resultDefinitionId": "20000000-0000-4000-8000-000000000001", "shortCode": "WDN",
                   "resultLabel": "Synthetic withdrawn", "level": "OFFENCE", "category": "F", "prompts": []}]}"""
                .formatted(bulkId, COURT_CENTRE, DAY,
                        String.join(", ", hearings.stream().map(id -> "\"" + id + "\"").toList()));
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting/batches"))
                .header("CJSCPPUID", USER).header("Content-Type", "application/json").timeout(PATIENCE)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The search's rows for the user, hearing id to its "Failed to share" label. */
    private Map<String, Boolean> labelsFor(final String user) throws IOException, InterruptedException {
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                        URI.create(baseUrl(port) + "/bulkresulting" + SEARCH_PATH)).header("CJSCPPUID", user)
                        .timeout(PATIENCE).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("search as %s", user).isEqualTo(200);
        final Map<String, Boolean> labels = new HashMap<>();
        MAPPER.readTree(response.body()).get("groups").valueStream()
                .flatMap(group -> group.get("hearings").valueStream())
                .forEach(row -> labels.put(row.get("hearingId").asString(), row.get("failedToShare").asBoolean()));
        return labels;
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
        kept++;
    }

    /** Waits until 005 has applied every event published so far. */
    private void applied() {
        await().atMost(PATIENCE).until(() -> jdbc.sql(
                        "SELECT count(*) = :n AND count(*) FILTER (WHERE state = 'APPLIED') = :n FROM bulk_event_inbox")
                .param("n", kept).query(Boolean.class).single());
    }

    /** Waits until the outcome source is active and its subscription has a consumer, so no publish is lost. */
    private void subscribed() {
        await().atMost(PATIENCE).until(outcomeSource::active);
        await().atMost(PATIENCE).until(() -> listeners.getListenerContainer("hearingOutcomes")
                instanceof DefaultMessageListenerContainer container && container.isRegisteredWithDestination());
    }

    private static String id(final UUID bulkId, final UUID hearing, final String step) {
        return bulkId + ":" + hearing + ":" + DAY + ":1:" + step;
    }

    private void saved(final UUID bulkId, final UUID hearing) {
        publish(DRAFT_SAVED, id(bulkId, hearing, "save"), ", \"hearingId\": \"%s\"".formatted(hearing));
    }

    private void attended(final UUID bulkId, final UUID hearing, final UUID defendant) {
        publish(ATTENDANCE_UPDATED, id(bulkId, hearing, "att:" + defendant), """
                , "hearingId": "%s", "defendantId": "%s", "attendanceDay": {"day": "%s"}"""
                .formatted(hearing, defendant, DAY));
    }

    private static void shareResult(final UUID hearing, final String lines) {
        WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + hearing + "/" + DAY + "/share-results")).atPriority(1)
                .withHeader("CJSCPPUID", equalTo(USER))
                .willReturn(okJson("{\"resultLines\": [" + lines + "]}")));
    }

    /** Hearing's draft of the day at the version given, as bulk's recorded save left it. */
    private static void draftAt(final UUID hearing, final int version) {
        WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + hearing + "/" + DAY + "/draft-result")).atPriority(1)
                .willReturn(okJson("""
                        {"version": %d, "hearingId": "%s", "resultLines": {"%s": {}}}"""
                        .formatted(version, hearing, UUID.randomUUID()))));
    }

    private static List<String> sharesSent() {
        return WIREMOCK.findAll(postRequestedFor(urlPathMatching(COMMANDS + "(/.*)?"))).stream()
                .map(request -> request.getHeader("CPPCLIENTCORRELATIONID")).filter(id -> id.endsWith(":share"))
                .toList();
    }

    // ---------------------------------------------------------------- reading and moving time

    private Map<String, Object> row(final UUID bulkId, final UUID hearing) {
        return jdbc.sql("""
                        SELECT status, step, failure_code, give_up_check, inflight_slot, version_read,
                               pending_defendant_id::text AS pending, claim_token IS NULL AS unclaimed
                        FROM bulk_resulting_hearing WHERE bulk_id = :b AND hearing_id = :h""")
                .param("b", bulkId).param("h", hearing).query().singleRow();
    }

    private String batch(final UUID bulkId) {
        return jdbc.sql("""
                        SELECT status || ':' || hearing_count || ':' || done_count || ':' || failed_count
                        FROM bulk_resulting WHERE bulk_id = :b""").param("b", bulkId).query(String.class).single();
    }

    /** The stopped instance's claim run out, as its claim length would see to: due and claimable again. */
    private void claimExpired(final UUID bulkId, final UUID hearing) {
        jdbc.sql("""
                        UPDATE bulk_resulting_hearing
                           SET next_attempt_at = now() - interval '1 second',
                               claim_deadline_at = now() - interval '2 seconds',
                               claim_expires_at = now() - interval '1 second'
                         WHERE bulk_id = :b AND hearing_id = :h AND claim_token IS NOT NULL""")
                .param("b", bulkId).param("h", hearing).update();
    }

    /** Polls, waiting on the database clock for each row's next due time, until the hearings are UNCONFIRMED. */
    private void polledUntilUnconfirmed(final UUID bulkId, final UUID... hearings) {
        await().atMost(PATIENCE).pollInterval(Duration.ofMillis(250)).until(() -> {
            if (jdbc.sql("""
                            SELECT count(*) > 0 FROM bulk_resulting_hearing
                            WHERE bulk_id = :b AND status = 'IN_PROGRESS' AND next_attempt_at <= clock_timestamp()""")
                    .param("b", bulkId).query(Boolean.class).single()) {
                poller.poll();
            }
            return List.of(hearings).stream().allMatch(hearing ->
                    UNCONFIRMED.equals(row(bulkId, hearing).get(STATUS)));
        });
    }

    /** The give-up budget passed since the hearing first and last became UNCONFIRMED. */
    private void budgetPassed(final UUID bulkId, final UUID hearing) {
        jdbc.sql("""
                        UPDATE bulk_resulting_hearing
                           SET first_unconfirmed_at = first_unconfirmed_at - interval '31 minutes',
                               last_unconfirmed_at = last_unconfirmed_at - interval '31 minutes'
                         WHERE bulk_id = :b AND hearing_id = :h""").param("b", bulkId).param("h", hearing).update();
    }

    private void reconcile() {
        jdbc.sql("DELETE FROM bulk_job_lock").update();
        reconcileScheduler.fire();
    }

    // ---------------------------------------------------------------- the journey

    /**
     * Drives the three hearings to their shares: B's and C's sent and answered as {@code answerC} says; A's sent by
     * an instance that stops before recording it, its claim then run out.
     */
    private UUID toTheShares(final Consumer<UUID> answerC) throws Exception {
        subscribed();
        final UUID bulkId = UUID.randomUUID();
        final HttpResponse<String> accepted = submit(bulkId, List.of(A, B, C));
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);

        poller.poll();
        poller.poll();
        for (final UUID hearing : List.of(A, B, C)) {
            assertThat(row(bulkId, hearing)).as("save sent").containsEntry(STEP, "DRAFT_SENT");
            saved(bulkId, hearing);
        }
        applied();
        poller.poll();
        assertThat(row(bulkId, A)).containsEntry("pending", A_DEFENDANT_1.toString());
        attended(bulkId, A, A_DEFENDANT_1);
        attended(bulkId, B, B_DEFENDANT);
        attended(bulkId, C, C_DEFENDANT);
        applied();
        poller.poll();
        assertThat(row(bulkId, A)).containsEntry("pending", A_DEFENDANT_2.toString());
        assertThat(row(bulkId, B)).as("B's share sent").containsEntry(STEP, "SHARE_SENT");
        assertThat(row(bulkId, C)).as("C's share sent").containsEntry(STEP, "SHARE_SENT");
        publish(VALIDATION, id(bulkId, B, "share"), ", \"hearingId\": \"%s\", \"hearingDay\": \"%s\", "
                .formatted(B, DAY) + "\"rulesEvaluated\": [\"SYN-1\"]");
        answerC.accept(bulkId);
        attended(bulkId, A, A_DEFENDANT_2);
        applied();
        draftAt(B, (Integer) row(bulkId, B).get("version_read") + 1);

        STOP_AFTER_SHARE.set(A);
        assertThatThrownBy(poller::poll).as("A's instance stops after its share is sent")
                .hasCauseInstanceOf(InstanceStopped.class);
        assertThat(sharesSent()).as("A's share reached hearing").contains(id(bulkId, A, "share"));
        assertThat(row(bulkId, A)).as("its result never recorded: still claimed at the share")
                .containsEntry(STATUS, IN_PROGRESS).containsEntry(STEP, "SHARE_SENT").containsEntry("unclaimed", false);
        claimExpired(bulkId, A);
        return bulkId;
    }

    /** The end state both journeys share, with the batch's roll-up as given (status:hearings:done:failed). */
    private void assertTheEnd(final UUID bulkId, final String rolledUp) throws Exception {
        assertThat(sharesSent()).as("each hearing's share sent once: nothing shared twice")
                .containsExactlyInAnyOrder(id(bulkId, A, "share"), id(bulkId, B, "share"), id(bulkId, C, "share"));
        assertThat(batch(bulkId)).as("the batch's roll-up").isEqualTo(rolledUp);
        assertThat(row(bulkId, A)).containsEntry(STATUS, "SUCCESS").containsEntry("inflight_slot", null);
        assertThat(row(bulkId, B)).containsEntry(STATUS, "VALIDATION_FAILED").containsEntry("inflight_slot", null);
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM bulk_resulting_hearing
                        WHERE bulk_id = :b AND status IN ('PENDING', 'IN_PROGRESS', 'UNCONFIRMED')""")
                .param("b", bulkId).query(Integer.class).single()).as("no row in flight").isZero();
        assertThat(PipelineInvariants.held(jdbc)).as("every slot released").isZero();
        PipelineInvariants.checkAtRest(jdbc, 10);
        assertThat(jdbc.sql("SELECT bulk_id FROM bulk_draft_owner WHERE hearing_id = :h AND hearing_day = CAST(:d AS date)")
                .param("h", B).param("d", DAY).query(UUID.class).list()).as("B's recorded draft").containsExactly(bulkId);
        for (final String user : List.of(USER, OTHER_USER)) {
            final Map<String, Boolean> labels = labelsFor(user);
            assertThat(labels).as("A shared by bulk: hidden from %s", user).doesNotContainKey(A.toString());
            assertThat(labels).as("B listed with \"Failed to share\" for %s", user).containsEntry(B.toString(), true);
        }
        assertThat(WIREMOCK.getAllServeEvents()).as("every CP call made as the submitter, or as the searching user")
                .allSatisfy(served -> assertThat(served.getRequest().getHeader("CJSCPPUID")).isIn(USER, OTHER_USER));
    }

    /** A moved to UNCONFIRMED by 006, then its late share success applied: SUCCESS. */
    private void lateSuccessForA(final UUID bulkId) {
        assertThat(row(bulkId, A)).as("A UNCONFIRMED, its slot freed").containsEntry(STATUS, UNCONFIRMED)
                .containsEntry("inflight_slot", null);
        publish(SUCCESS, id(bulkId, A, "share"), ", \"hearingId\": \"%s\"".formatted(A));
        applied();
        assertThat(row(bulkId, A)).as("the late success wins").containsEntry(STATUS, "SUCCESS");
    }

    @Test
    @DisplayName("A stopped after its share then late SUCCESS, B VALIDATION_FAILED, C STATE 207 then UNATTRIBUTED at "
            + "its deadline: PARTIAL, two done, one failed, every slot released")
    void three_hearings_with_mixed_outcomes_and_a_restart_should_end_partial_with_every_slot_released()
            throws Exception {
        final UUID bulkId = toTheShares(batchId -> {
            shareResult(C, "");
            publish(MANAGE, id(batchId, C, "share"), ", \"hearingId\": \"%s\", \"error\": {\"type\": \"STATE\", "
                    .formatted(C) + "\"code\": \"207\", \"reason\": \"Synthetic free text\"}, \"info\": "
                    + "{\"hearingDay\": \"%s\", \"lastUpdatedVersion\": 3}".formatted(DAY));
        });
        assertThat(row(bulkId, C)).as("C parked by 005").containsEntry(STATUS, UNCONFIRMED)
                .containsEntry("failure_code", "ALL_TARGETS_SHARED_PENDING");

        polledUntilUnconfirmed(bulkId, A);
        lateSuccessForA(bulkId);
        reconcile();
        assertThat(row(bulkId, C)).as("read lag: waited out before its deadline").containsEntry(STATUS, UNCONFIRMED);
        budgetPassed(bulkId, C);
        reconcile();

        assertThat(row(bulkId, C)).as("C given up at its deadline").containsEntry(STATUS, "SHARED_ELSEWHERE")
                .containsEntry("failure_code", "UNATTRIBUTED").containsEntry("give_up_check", null);
        assertTheEnd(bulkId, "PARTIAL:3:2:1");
        for (final String user : List.of(USER, OTHER_USER)) {
            assertThat(labelsFor(user)).as("C hidden, with no label, from %s", user).doesNotContainKey(C.toString());
        }
    }

    @Test
    @DisplayName("The same with C's day showing only another clerk's partial share and no 207: C NOT_SHARED at its "
            + "deadline, the batch still PARTIAL")
    void the_same_with_a_clerks_partial_share_of_c_should_give_c_up_not_shared_and_stay_partial() throws Exception {
        final UUID bulkId = toTheShares(batchId -> {
        });

        polledUntilUnconfirmed(bulkId, A, C);
        lateSuccessForA(bulkId);
        shareResult(C, """
                {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "%s", "delegatedPowers": {"userId": "%s"}}"""
                .formatted(UUID.randomUUID(), C_OFFENCE_1, DAY, CLERK));
        budgetPassed(bulkId, C);
        reconcile();

        assertThat(row(bulkId, C)).as("partly shared at its deadline: NOT_SHARED, unverified")
                .containsEntry(STATUS, "NOT_SHARED").containsEntry("failure_code", "OUTCOME_NOT_CONFIRMED")
                .containsEntry("give_up_check", "UNVERIFIED");
        assertTheEnd(bulkId, "PARTIAL:3:1:2");
        for (final String user : List.of(USER, OTHER_USER)) {
            assertThat(labelsFor(user)).as("C listed with \"Failed to share\" for %s", user)
                    .containsEntry(C.toString(), true);
        }
    }

    @Test
    @DisplayName("A lost move to UNCONFIRMED writes nothing and leaves its claim to expire; the row is moved on its "
            + "next claim")
    void a_lost_move_should_leave_the_row_to_be_moved_on_its_next_claim() throws Exception {
        subscribed();
        final UUID bulkId = UUID.randomUUID();
        final HttpResponse<String> accepted = submit(bulkId, List.of(B));
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        poller.poll();
        poller.poll();
        saved(bulkId, B);
        applied();
        poller.poll();
        attended(bulkId, B, B_DEFENDANT);
        applied();
        poller.poll();
        assertThat(row(bulkId, B)).as("share sent").containsEntry(STEP, "SHARE_SENT");
        await().atMost(PATIENCE).until(() -> jdbc.sql("""
                        SELECT next_attempt_at <= clock_timestamp() FROM bulk_resulting_hearing
                        WHERE bulk_id = :b AND hearing_id = :h""").param("b", bulkId).param("h", B)
                .query(Boolean.class).single());
        final List<PipelineRow> claimed = rows.claim("mixed-outcome-it", 1, Set.of(bulkId));
        assertThat(claimed).as("claimed past its wait").hasSize(1);
        final PipelineRow held = claimed.getFirst();
        // Another writer changes the row under the claim, as an outcome applied meanwhile would.
        jdbc.sql("UPDATE bulk_resulting_hearing SET row_version = row_version + 1 WHERE bulk_id = :b AND hearing_id = :h")
                .param("b", bulkId).param("h", B).update();

        assertThat(move.moveToUnconfirmed(held.ref(), held.rowVersion(), held.claimToken())).as("the move is lost")
                .isFalse();

        assertThat(row(bulkId, B)).as("nothing written, the claim left to expire").containsEntry(STATUS, IN_PROGRESS)
                .containsEntry("unclaimed", false).containsEntry("inflight_slot", held.inflightSlot());
        assertThat(PipelineInvariants.held(jdbc)).as("its slot still held").isEqualTo(1);
        claimExpired(bulkId, B);

        polledUntilUnconfirmed(bulkId, B);

        assertThat(row(bulkId, B)).as("moved on its next claim, its slot freed").containsEntry("inflight_slot", null)
                .containsEntry("unclaimed", true);
        assertThat(sharesSent()).as("the share never sent again").containsExactly(id(bulkId, B, "share"));
        PipelineInvariants.checkAtRest(jdbc, 10);
    }
}

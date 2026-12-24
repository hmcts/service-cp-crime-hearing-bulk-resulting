package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcBulkDraftVersions;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.batch.RunFence;
import uk.gov.hmcts.cp.bulkresulting.config.ReconcileSettingsValidator;
import uk.gov.hmcts.cp.bulkresulting.cp.ReconcileHearingReader;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingQueries;
import uk.gov.hmcts.cp.bulkresulting.reconcile.HearingRecordReader;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileDecider;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLock;
import uk.gov.hmcts.cp.bulkresulting.scheduling.JdbcRunLock;
import uk.gov.hmcts.cp.bulkresulting.scheduling.ReconcileScheduler;
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchState;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * The service starts against a real Postgres, reports ready without a user, and serves
 * {@code GET /config} and {@code GET /} through the real authorisation filter; the search reads bulk's
 * own draft versions from the ownership record; reconcile's settings are checked at start-up; and
 * reconcile's beans (006 T021) are wired once each, with its own hearing reader on its own timeouts,
 * beside 004's one {@code HearingQueries} bean, and its firing registered with the scheduler.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ServiceStartupIT {

    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));

    @LocalServerPort
    private int port;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private BatchState batchState;
    @Autowired
    private ApplicationContext context;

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
        registry.add("authz.http.identity-url-template", () -> baseUrl(WIREMOCK) + PERMISSIONS);
    }

    private HttpResponse<String> call(final String path, final String user) throws Exception {
        final HttpRequest.Builder request = HttpRequest.newBuilder(
                URI.create(baseUrl(port) + "/bulkresulting" + path)).GET();
        if (user != null) {
            request.header("CJSCPPUID", user);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void the_connection_pool_should_hold_twenty_connections_by_default() {
        assertThat(dataSource).isInstanceOf(HikariDataSource.class);
        assertThat(((HikariDataSource) dataSource).getMaximumPoolSize()).isEqualTo(20);
    }

    @Test
    void the_search_should_read_bulks_own_draft_versions_from_the_ownership_record() {
        assertThat(batchState).extracting("draftVersions").isInstanceOf(JdbcBulkDraftVersions.class);
    }

    @Test
    void reconciles_beans_should_be_wired_once_each_with_its_own_reader() {
        for (final Class<?> type : List.of(HearingRecordReader.class, RunLock.class, RunFence.class,
                ReconcileStore.class, ReconcileDecider.class, ReconcileRunner.class, ReconcileScheduler.class,
                ReconcileSettingsValidator.class)) {
            assertThat(context.getBeansOfType(type)).as(type.getSimpleName()).hasSize(1);
        }
        assertThat(context.getBean(RunLock.class)).isInstanceOf(JdbcRunLock.class);
        assertThat(context.getBean(ReconcileStore.class)).isInstanceOf(JdbcReconcileStore.class);
        assertThat(context.getBeansOfType(HearingQueries.class)).as("one HearingQueries bean, 004's")
                .hasSize(1).allSatisfy((name, queries) -> assertThat(queries).isNotInstanceOf(
                        ReconcileHearingReader.class));
        assertThat(context.getBean(HearingRecordReader.class)).isInstanceOf(ReconcileHearingReader.class)
                .as("the reader's read timeout: reconcile's 10 s, not the pipeline's 15 s")
                .extracting("client.http.restClient.clientRequestFactory.readTimeout")
                .isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void reconcile_should_be_fired_by_the_scheduler() {
        assertThat(context.getBeansOfType(ScheduledTaskHolder.class).values().stream()
                .flatMap(holder -> holder.getScheduledTasks().stream())
                .map(task -> task.getTask().getRunnable().toString()))
                .as("ReconcileScheduler.fire registered with the scheduler")
                .containsOnlyOnce(ReconcileScheduler.class.getName() + ".fire");
    }

    @Test
    void the_service_should_hold_exactly_one_reconcile_settings_validator() {
        assertThat(context.getBeansOfType(ReconcileSettingsValidator.class))
                .as("the start-up refusal of reconcile's settings (FR-026)").hasSize(1);
    }

    @Test
    void readiness_should_be_up_without_a_user() throws Exception {
        final HttpResponse<String> response = call("/actuator/health/readiness", null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("UP");
    }

    @Test
    void config_should_admit_any_identified_caller_and_look_up_their_permissions() throws Exception {
        final String user = UUID.randomUUID().toString();

        final HttpResponse<String> response = call("/config", user);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"maxBatchSize\":100").doesNotContain("searchWindowDays");
        WIREMOCK.verify(getRequestedFor(urlPathEqualTo(PERMISSIONS)).withHeader("CJSCPPUID", equalTo(user)));
    }

    @Test
    void config_should_refuse_a_request_without_a_user() throws Exception {
        assertThat(call("/config", null).statusCode()).isEqualTo(401);
    }

    @Test
    void root_should_answer_an_identified_caller() throws Exception {
        final HttpResponse<String> response = call("/", UUID.randomUUID().toString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("bulk-resulting");
    }

    @Test
    void batch_stub_should_accept_all_hearings_for_a_permitted_user() throws Exception {
        final UUID bulkId = UUID.randomUUID();
        final String body = submission(bulkId, """
                ["33333333-3333-4333-8333-000000000001", "33333333-3333-4333-8333-000000000002"]
                """);
        final HttpResponse<String> response = submit(body);

        assertThat(response.statusCode()).isEqualTo(202);
        final JsonMapper mapper = JsonMapper.builder().build();
        assertThat(mapper.readTree(response.body())).isEqualTo(mapper.readTree("""
                {"bulkId":"%s","takenCount":2,"notTakenHearingIds":[]}
                """.formatted(bulkId)));
    }

    @Test
    void batch_stub_should_refuse_an_empty_hearing_list() throws Exception {
        final HttpResponse<String> response = submit(submission(UUID.randomUUID(), "[]"));

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("INVALID_REQUEST");
    }

    private static String submission(final UUID bulkId, final String hearingIds) {
        return """
                {
                  "bulkId": "%s",
                  "courtCentreId": "11111111-1111-4111-8111-111111111111",
                  "hearingDate": "2026-12-01",
                  "hearingIds": %s,
                  "attendanceType": "NOT_PRESENT",
                  "template": [{
                    "lineId": "aaaaaaaa-aaaa-4aaa-8aaa-000000000001",
                    "resultDefinitionId": "dddddddd-dddd-4ddd-8ddd-000000000001",
                    "shortCode": "BWTD", "resultLabel": "Enforcement warrant with bail (dated)",
                    "level": "OFFENCE", "category": "A", "prompts": []
                  }]
                }
                """.formatted(bulkId, hearingIds);
    }

    private HttpResponse<String> submit(final String body) throws Exception {
        final HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting/batches"))
                .header("CJSCPPUID", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();

        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}

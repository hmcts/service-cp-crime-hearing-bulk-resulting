package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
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
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * With the default settings the UI stub answers {@code POST /batches}: the court consistency and
 * template checks are not built yet, so no hearing can be taken (constitution Principle VI).
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BatchSubmitDisabledIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient jdbcClient;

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
    static void cpBaseUrl(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> baseUrl(WIREMOCK));
        registry.add("authz.http.identity-url-template", () -> baseUrl(WIREMOCK)
                + "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions");
    }

    @Test
    void dispatch_off_by_default_should_claim_nothing_while_rows_are_due() {
        PipelineRows.clear(jdbcClient);
        PipelineRows.batch(jdbcClient, "NOT_PRESENT");
        PipelineRows.row(jdbcClient, UUID.randomUUID(), "IN_PROGRESS", "DRAFT_SAVED", "");

        poller.poll();

        assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing WHERE claim_token IS NULL "
                + "AND step = 'DRAFT_SAVED' AND inflight_slot IS NULL").query(Integer.class).single()).isOne();
        assertThat(WIREMOCK.getAllServeEvents()).noneMatch(event -> event.getRequest().getUrl().contains("command"));
        PipelineRows.clear(jdbcClient);
    }

    @Test
    void submit_with_the_default_settings_should_be_answered_by_the_stub_and_store_nothing() throws Exception {
        stubPermission("Bulk resulting for Enforcement");

        assertThat(submit(UUID.randomUUID().toString())).isEqualTo(202);
        assertNothingStoredOrCalled();
    }

    @Test
    void submit_without_the_permission_should_be_refused_403_by_default() throws Exception {
        stubPermission("Some Other Object");

        assertThat(submit(UUID.randomUUID().toString())).isEqualTo(403);
        assertNothingStoredOrCalled();
    }

    @Test
    void submit_without_a_user_should_be_refused_401() throws Exception {
        stubPermission("Bulk resulting for Enforcement");

        assertThat(submit(null)).isEqualTo(401);
        assertNothingStoredOrCalled();
    }

    private static void stubPermission(final String object) {
        WIREMOCK.stubFor(get(urlPathEqualTo(
                "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions"))
                .willReturn(okJson("{\"groups\": [], \"switchableRoles\": [], \"permissions\": [{\"permissionId\": \""
                        + UUID.randomUUID() + "\", \"object\": \"" + object + "\","
                        + " \"action\": \"Home page link\"}]}")));
    }

    private int submit(final String user) throws Exception {
        final HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create(baseUrl(port) + "/bulkresulting/batches"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(submission()));
        if (user != null) {
            request.header("CJSCPPUID", user);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private void assertNothingStoredOrCalled() {
        assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting").query(Integer.class).single()).isZero();
        assertThat(WIREMOCK.getAllServeEvents()).allSatisfy(event -> assertThat(event.getRequest().getUrl())
                .contains("/permissions"));
    }

    private static String submission() {
        return """
                {
                  "bulkId": "%s",
                  "courtCentreId": "11111111-1111-4111-8111-111111111111",
                  "hearingDate": "2026-12-01",
                  "hearingIds": ["33333333-3333-4333-8333-000000000001"],
                  "template": [{
                    "lineId": "aaaaaaaa-aaaa-4aaa-8aaa-000000000001",
                    "resultDefinitionId": "dddddddd-dddd-4ddd-8ddd-000000000001",
                    "shortCode": "BWTD", "resultLabel": "Enforcement warrant with bail (dated)",
                    "level": "OFFENCE", "category": "A", "prompts": []
                  }]
                }
                """.formatted(UUID.randomUUID());
    }
}

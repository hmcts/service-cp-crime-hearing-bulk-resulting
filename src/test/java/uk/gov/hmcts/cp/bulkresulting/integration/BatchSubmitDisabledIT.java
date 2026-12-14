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
 * With the default settings {@code POST /batches} is not served: the court consistency and template
 * checks are not built yet, so no hearing can be taken (constitution Principle VI).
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
    void submit_with_the_default_settings_should_not_be_served_and_store_nothing() throws Exception {
        // Granted, so the filter admits the caller and the 404 shows the endpoint is not served.
        WIREMOCK.stubFor(get(urlPathEqualTo(
                "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions"))
                .willReturn(okJson("{\"groups\": [], \"switchableRoles\": [], \"permissions\": [{\"permissionId\": \""
                        + UUID.randomUUID() + "\", \"object\": \"Bulk resulting for Enforcement\","
                        + " \"action\": \"<to be confirmed>\"}]}")));
        final HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting/batches"))
                        .header("CJSCPPUID", UUID.randomUUID().toString())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"bulkId\": \"" + UUID.randomUUID() + "\"}"))
                        .build(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting").query(Integer.class).single()).isZero();
        assertThat(WIREMOCK.getAllServeEvents()).allSatisfy(event -> assertThat(event.getRequest().getUrl())
                .contains("/permissions"));
    }
}

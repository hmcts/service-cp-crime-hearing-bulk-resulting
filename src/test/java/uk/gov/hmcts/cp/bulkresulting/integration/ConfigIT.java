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
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.NestedTestConfiguration;
import org.testcontainers.containers.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * {@code GET /config} through the real HTTP stack and authorisation filter, for two configured batch
 * sizes: the body is {@code maxBatchSize} and nothing else (User Story 6), no reconcile setting among it
 * (006 FR-026).
 */
class ConfigIT {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");
    private static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    /** Reconcile's settings (006 FR-026), none of them published. */
    private static final List<String> RECONCILE_SETTINGS = List.of("interval", "giveUpBudget", "lockAtMostFor",
            "lockAtLeastFor", "runMargin", "connectTimeout", "readTimeout", "readsInFlight", "giveUpChecksPerRun",
            "giveUpChecksMaxPerRun", "verificationPeriod", "eventWait", "reconcile");

    @BeforeAll
    static void start() {
        POSTGRES.start();
        WIREMOCK.start();
    }

    @AfterAll
    static void stop() {
        WIREMOCK.stop();
        POSTGRES.stop();
    }

    private static void register(final DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> baseUrl(WIREMOCK));
        registry.add("authz.http.identity-url-template", () -> baseUrl(WIREMOCK)
                + "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions");
    }

    private static HttpResponse<String> config(final int port, final String user)
            throws IOException, InterruptedException {
        final HttpRequest.Builder request = HttpRequest.newBuilder(
                URI.create(baseUrl(port) + "/bulkresulting/config")).GET();
        if (user != null) {
            request.header("CJSCPPUID", user);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertOnlyMaxBatchSize(final HttpResponse<String> response, final int expected) {
        assertThat(response.statusCode()).isEqualTo(200);
        final JsonNode body = MAPPER.readTree(response.body());
        assertThat(body.propertyNames()).containsExactly("maxBatchSize");
        assertThat(body.propertyNames()).as("no reconcile setting published").doesNotContainAnyElementsOf(
                RECONCILE_SETTINGS);
        assertThat(body.get("maxBatchSize").asInt()).isEqualTo(expected);
    }

    @Nested
    @DisplayName("Batch size 100")
    @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = "bulkresulting.search.max-batch-size=100")
    class BatchSizeHundred {

        @LocalServerPort
        private int port;

        @DynamicPropertySource
        static void properties(final DynamicPropertyRegistry registry) {
            register(registry);
        }

        @Test
        void config_should_return_max_batch_size_100_and_nothing_else() throws Exception {
            assertOnlyMaxBatchSize(config(port, UUID.randomUUID().toString()), 100);
        }

        @Test
        void config_without_a_user_should_be_401() throws Exception {
            assertThat(config(port, null).statusCode()).isEqualTo(401);
        }

        @Test
        void config_with_a_user_id_that_is_not_a_uuid_should_still_answer() throws Exception {
            assertOnlyMaxBatchSize(config(port, "not-a-uuid"), 100);
        }
    }

    @Nested
    @DisplayName("Batch size 50")
    @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = "bulkresulting.search.max-batch-size=50")
    class BatchSizeFifty {

        @LocalServerPort
        private int port;

        @DynamicPropertySource
        static void properties(final DynamicPropertyRegistry registry) {
            register(registry);
        }

        @Test
        void config_should_return_the_configured_max_batch_size_and_nothing_else() throws Exception {
            assertOnlyMaxBatchSize(config(port, UUID.randomUUID().toString()), 50);
        }

        @Test
        void config_without_a_user_should_be_401() throws Exception {
            assertThat(config(port, null).statusCode()).isEqualTo(401);
        }
    }
}

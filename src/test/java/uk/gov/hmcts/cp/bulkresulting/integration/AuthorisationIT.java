package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * The permission rule over every endpoint the service maps (003 User Story 7, FR-031, FR-036, FR-037,
 * SC-008), through the real HTTP stack and the authorisation filter, with the submit switched on so a
 * refusal is shown to store nothing. usersgroups' permissions read is the only stub: any other request
 * in the WireMock journal is a call the endpoint made. The service root, which carries no business data
 * and admits any identified caller, is not one of these endpoints. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"bulkresulting.cp.initial-backoff=1ms", "bulkresulting.submit.enabled=true"})
class AuthorisationIT {

    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID SEEDED = UUID.fromString("b1000000-0000-4000-8000-000000000001");
    private static final UUID HEARING = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final String SEARCH = "/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01";
    private static final String CONFIG = "/config";
    private static final String DETAIL = "/batches/" + SEEDED;
    private static final String LIST = "/batches?court=" + COURT;
    private static final String SUBMIT = "/batches";
    private static final String POST = "POST";
    private static final String BULK_PERMISSION = "{\"permissionId\": \"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb\","
            + " \"object\": \"Bulk resulting for Enforcement\", \"action\": \"Home page link\"}";
    private static final String OTHER_PERMISSION = "{\"permissionId\": \"cccccccc-cccc-4ccc-8ccc-cccccccccccc\","
            + " \"object\": \"Bulk resulting for Enforcement\", \"action\": \"Edit\"}";
    private static final String SUPPORT_GROUP = "{\"groupId\": \"dddddddd-dddd-4ddd-8ddd-dddddddddddd\","
            + " \"groupName\": \"Second Line Support\"}";
    private static final String OTHER_GROUP = "{\"groupId\": \"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa\","
            + " \"groupName\": \"Legal Advisers\"}";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions());

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient jdbcClient;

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
    static void properties(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> baseUrl(WIREMOCK));
        registry.add("authz.http.identity-url-template", () -> baseUrl(WIREMOCK) + PERMISSIONS);
    }

    @BeforeEach
    void resetState() {
        WIREMOCK.resetAll();
        jdbcClient.sql("DELETE FROM bulk_resulting_hearing").update();
        jdbcClient.sql("DELETE FROM bulk_resulting").update();
        jdbcClient.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, status, template_validation_mode)
                        VALUES (:b, :u, 'hash', :c, DATE '2026-12-01', DATE '2026-12-01', '[]'::jsonb,
                                'IN_PROGRESS', 'enforce')""")
                .param("b", SEEDED).param("u", UUID.fromString(USER)).param("c", COURT).update();
        jdbcClient.sql("INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, next_attempt_at) "
                        + "VALUES (:b, :h, 'PENDING', now())")
                .param("b", SEEDED).param("h", HEARING).update();
    }

    private static void grant(final String groups, final String permissions) {
        WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"groups\": [" + groups + "], \"switchableRoles\": [], \"permissions\": ["
                        + permissions + "]}")));
    }

    private HttpResponse<String> call(final String method, final String path) throws IOException, InterruptedException {
        final HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting" + path))
                .header("CJSCPPUID", USER);
        if (POST.equals(method)) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("""
                    {"bulkId": "%s", "courtCentreId": "%s", "hearingDate": "2026-12-01", "hearingIds": ["%s"],
                     "template": [{"lineId": "44444444-4444-4444-8444-444444444441", "childLineIds": [],
                       "resultDefinitionId": "22222222-2222-4222-8222-222222222222", "shortCode": "WDN",
                       "resultLabel": "Withdrawn", "level": "OFFENCE", "category": "F", "prompts": []}]}"""
                    .formatted(UUID.randomUUID(), COURT, UUID.randomUUID())));
        } else {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Every endpoint the service maps, each with the method it is mapped for. */
    private Map<String, Integer> everyEndpoint() throws IOException, InterruptedException {
        return Map.of(
                "GET " + SEARCH, call("GET", SEARCH).statusCode(),
                "HEAD " + SEARCH, call("HEAD", SEARCH).statusCode(),
                "GET " + CONFIG, call("GET", CONFIG).statusCode(),
                POST + " " + SUBMIT, call(POST, SUBMIT).statusCode(),
                "GET " + DETAIL, call("GET", DETAIL).statusCode(),
                "HEAD " + DETAIL, call("HEAD", DETAIL).statusCode(),
                "GET " + LIST, call("GET", LIST).statusCode(),
                "HEAD " + LIST, call("HEAD", LIST).statusCode());
    }

    /** Nothing but usersgroups' permissions read was called, each as the caller. */
    private static void assertOnlyThePermissionsReadWasMade() {
        final List<LoggedRequest> requests = WIREMOCK.findAll(anyRequestedFor(anyUrl()));
        assertThat(requests).isNotEmpty().allSatisfy(request -> {
            assertThat(request.getUrl()).startsWith(PERMISSIONS);
            assertThat(request.getHeader("CJSCPPUID")).isEqualTo(USER);
        });
    }

    /** The seeded batch and its row, unchanged, and nothing else stored. */
    private void assertNothingStored() {
        assertThat(jdbcClient.sql("SELECT bulk_id FROM bulk_resulting").query(UUID.class).list())
                .containsExactly(SEEDED);
        assertThat(jdbcClient.sql("SELECT status FROM bulk_resulting_hearing").query(String.class).list())
                .containsExactly("PENDING");
    }

    @Nested
    @DisplayName("A caller without the permission (User Story 7 sc 1)")
    class WithoutThePermission {

        @ParameterizedTest
        @ValueSource(strings = {"", OTHER_PERMISSION})
        void every_endpoint_should_be_403_with_no_call_made_and_nothing_stored(final String permission)
                throws Exception {
            grant(OTHER_GROUP, permission);

            assertThat(everyEndpoint()).allSatisfy((endpoint, status) ->
                    assertThat(status).as(endpoint).isEqualTo(403));
            assertOnlyThePermissionsReadWasMade();
            assertNothingStored();
        }
    }

    @Nested
    @DisplayName("A caller with the permission")
    class WithThePermission {

        @Test
        void both_batch_reads_should_answer_with_no_call_but_the_permissions_read() throws Exception {
            grant(OTHER_GROUP, BULK_PERMISSION);

            final HttpResponse<String> detail = call("GET", DETAIL);
            final HttpResponse<String> list = call("GET", LIST);

            assertThat(detail.statusCode()).as(detail.body()).isEqualTo(200);
            assertThat(detail.body()).contains(SEEDED.toString());
            assertThat(list.statusCode()).as(list.body()).isEqualTo(200);
            assertThat(list.body()).contains(SEEDED.toString());
            assertOnlyThePermissionsReadWasMade();
        }
    }

    @Nested
    @DisplayName("A Second Line Support member without the permission (User Story 7 sc 2)")
    class SecondLineSupport {

        @Test
        void both_batch_reads_should_answer_and_every_other_endpoint_should_be_403() throws Exception {
            grant(OTHER_GROUP + ", " + SUPPORT_GROUP, OTHER_PERMISSION);

            final HttpResponse<String> detail = call("GET", DETAIL);
            final HttpResponse<String> list = call("GET", LIST);

            assertThat(detail.statusCode()).as(detail.body()).isEqualTo(200);
            assertThat(detail.body()).contains(SEEDED.toString());
            assertThat(list.statusCode()).as(list.body()).isEqualTo(200);
            assertThat(list.body()).contains(SEEDED.toString());
            assertThat(call("HEAD", DETAIL).statusCode()).isEqualTo(200);
            assertThat(call("HEAD", LIST).statusCode()).isEqualTo(200);
            assertThat(call(POST, SUBMIT).statusCode()).isEqualTo(403);
            assertThat(call("GET", SEARCH).statusCode()).isEqualTo(403);
            assertThat(call("HEAD", SEARCH).statusCode()).isEqualTo(403);
            assertThat(call("GET", CONFIG).statusCode()).isEqualTo(403);
            assertOnlyThePermissionsReadWasMade();
            assertNothingStored();
        }

        @Test
        void another_method_on_a_batch_path_should_still_be_403() throws Exception {
            grant(SUPPORT_GROUP, BULK_PERMISSION);

            assertThat(call("DELETE", DETAIL).statusCode()).isEqualTo(403);
            assertThat(call("PUT", DETAIL).statusCode()).isEqualTo(403);
            assertThat(call("DELETE", SUBMIT).statusCode()).isEqualTo(403);
            assertThat(call("GET", DETAIL + "/more").statusCode()).isEqualTo(403);
            assertNothingStored();
        }
    }

    @Nested
    @DisplayName("usersgroups' permissions read failing (User Story 7 sc 3, FR-037)")
    class PermissionsReadFailing {

        @ParameterizedTest
        @ValueSource(ints = {401, 403, 404, 500, 503})
        void every_endpoint_should_be_the_filters_403_with_no_call_made_and_nothing_stored(final int status)
                throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).withHeader("CJSCPPUID", equalTo(USER))
                    .willReturn(aResponse().withStatus(status)));

            assertThat(everyEndpoint()).allSatisfy((endpoint, answer) ->
                    assertThat(answer).as(endpoint).isEqualTo(403));
            assertOnlyThePermissionsReadWasMade();
            assertNothingStored();
        }

        @Test
        void a_reset_connection_should_be_the_filters_403_on_every_endpoint() throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS))
                    .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertThat(everyEndpoint()).allSatisfy((endpoint, answer) ->
                    assertThat(answer).as(endpoint).isEqualTo(403));
            assertOnlyThePermissionsReadWasMade();
            assertNothingStored();
        }
    }
}

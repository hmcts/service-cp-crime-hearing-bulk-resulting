package uk.gov.hmcts.cp.bulkresulting.cp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallAttempt;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.security.UserPermissions;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * usersgroups' logged-in-user permissions for the access re-check (004 contracts/consumed-apis.md,
 * usersgroups; FR-034's query column), against WireMock. Every fixture is synthetic.
 */
class UsersGroupsPermissionsClientIT {

    private static final String PATH =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String ACCEPT = "application/vnd.usersgroups.get-logged-in-user-permissions+json";
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());
    private static final String BODY = """
            {"groups": [{"groupId": "%s", "groupName": "Court Clerks", "prosecutingAuthority": null}],
             "switchableRoles": [],
             "permissions": [
               {"permissionId": "%s", "object": "Bulk resulting for Enforcement", "action": "Home page link",
                "description": "synthetic"},
               {"permissionId": "%s", "object": "Results", "action": "View"}]}"""
            .formatted(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

    private UsersGroupsPermissionsClient client;

    @BeforeAll
    static void start() {
        WIREMOCK.start();
    }

    @AfterAll
    static void stop() {
        WIREMOCK.stop();
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
        client = new UsersGroupsPermissionsClient(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2),
                Duration.ofSeconds(5));
    }

    private static void answer(final String body) {
        WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson(body)));
    }

    @Nested
    @DisplayName("A 2xx")
    class Answer {

        @Test
        void permissions_should_be_read_as_the_submitter_with_the_exact_media_type_and_no_correlation_id() {
            answer(BODY);

            client.permissions(SUBMITTER);

            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(PATH))
                    .withHeader("Accept", equalTo(ACCEPT))
                    .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", absent()));
        }

        @Test
        void permissions_should_map_the_group_names_and_each_permissions_object_and_action() {
            answer(BODY);

            assertThat(client.permissions(SUBMITTER)).isEqualTo(new QueryResult.Ok<>(new UserPermissions(
                    List.of("Court Clerks"),
                    List.of(new UserPermissions.Permission("Bulk resulting for Enforcement", "Home page link"),
                            new UserPermissions.Permission("Results", "View")))));
        }

        @Test
        void permissions_with_no_groups_and_an_empty_list_should_be_none() {
            answer("{\"permissions\": []}");

            assertThat(client.permissions(SUBMITTER))
                    .isEqualTo(new QueryResult.Ok<>(new UserPermissions(List.of(), List.of())));
        }

        @Test
        void a_group_without_a_name_should_be_dropped() {
            answer("""
                    {"groups": [{"groupId": "g1"}, {"groupName": null}, {"groupName": "Court Clerks"}],
                     "permissions": []}""");

            assertThat(client.permissions(SUBMITTER))
                    .isEqualTo(new QueryResult.Ok<>(new UserPermissions(List.of("Court Clerks"), List.of())));
        }

        @Test
        void a_permission_without_an_object_or_an_action_should_hold_no_value_for_it() {
            answer("""
                    {"permissions": [{"action": "Home page link"}, {"object": null, "action": "View"},
                                     {"object": "Bulk resulting for Enforcement"},
                                     {"object": "Results", "action": null}]}""");

            assertThat(client.permissions(SUBMITTER)).isEqualTo(new QueryResult.Ok<>(new UserPermissions(List.of(),
                    List.of(new UserPermissions.Permission(null, "Home page link"),
                            new UserPermissions.Permission(null, "View"),
                            new UserPermissions.Permission("Bulk resulting for Enforcement", null),
                            new UserPermissions.Permission("Results", null)))));
        }

        @ParameterizedTest
        @ValueSource(strings = {
            "",
            "not json",
            "[]",
            "{}",
            "{\"permissions\": null}",
            "{\"permissions\": {}}",
            "{\"permissions\": [\"Bulk resulting for Enforcement\"]}",
            "{\"permissions\": [{\"object\": 1, \"action\": \"Home page link\"}]}",
            "{\"groups\": {}, \"permissions\": []}",
            "{\"groups\": [\"Court Clerks\"], \"permissions\": []}"
        })
        void an_unreadable_or_incomplete_answer_should_be_unreadable(final String body) {
            WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody(body)));

            assertThat(client.permissions(SUBMITTER)).isEqualTo(new QueryResult.Unreadable<>());
        }
    }

    @Nested
    @DisplayName("Call results (FR-034, query column): one request, no retry")
    class Results {

        @ParameterizedTest
        @CsvSource({"401, Refused", "403, Refused", "408, Unavailable", "429, Unavailable", "500, Unavailable",
            "502, Unavailable", "503, Unavailable", "504, Unavailable", "302, Rejected", "400, Rejected",
            "404, Rejected", "409, Rejected"})
        void each_status_should_be_classified_after_one_request(final int status, final String kind) {
            WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(status)));

            assertThat(client.permissions(SUBMITTER).getClass().getSimpleName()).isEqualTo(kind);
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void the_status_should_be_carried_for_the_detail() {
            WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(503)));
            assertThat(client.permissions(SUBMITTER)).isEqualTo(new QueryResult.Unavailable<>("status=503"));

            WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(403)));
            assertThat(client.permissions(SUBMITTER)).isEqualTo(new QueryResult.Refused<>(403));

            WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(404)));
            assertThat(client.permissions(SUBMITTER)).isEqualTo(new QueryResult.Rejected<>(404));
        }

        @Test
        void a_read_timeout_or_a_reset_should_be_unavailable() {
            final UsersGroupsPermissionsClient impatient = new UsersGroupsPermissionsClient(
                    Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2), Duration.ofMillis(200));
            WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson(BODY).withFixedDelay(1500)));
            assertThat(impatient.permissions(SUBMITTER)).isEqualTo(new QueryResult.Unavailable<>("failure=timeout"));

            WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
            assertThat(client.permissions(SUBMITTER)).isEqualTo(new QueryResult.Unavailable<>("failure=reset"));
        }

        @Test
        void a_refused_connection_should_be_unavailable() throws IOException {
            final int closedPort;
            try (ServerSocket socket = new ServerSocket(0)) {
                closedPort = socket.getLocalPort();
            }

            assertThat(new UsersGroupsPermissionsClient(Loopback.baseUrl(closedPort), Duration.ofSeconds(2),
                    Duration.ofSeconds(5)).permissions(SUBMITTER))
                    .isEqualTo(new QueryResult.Unavailable<>("failure=connection-refused"));
        }
    }

    @Test
    void each_attempt_should_be_told_to_the_call_hook() {
        final CallObserver observer = mock(CallObserver.class);
        answer(BODY);

        new UsersGroupsPermissionsClient(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2), Duration.ofSeconds(5),
                observer).permissions(SUBMITTER);

        final ArgumentCaptor<CallAttempt> attempt = ArgumentCaptor.forClass(CallAttempt.class);
        verify(observer).attemptEnded(attempt.capture());
        assertThat(attempt.getValue()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                "usersgroups", "usersgroups.get-logged-in-user-permissions", "pipeline", "read",
                CallAttempt.Outcome.SUCCESS, 200, null, Duration.ZERO, 1, true));
    }
}

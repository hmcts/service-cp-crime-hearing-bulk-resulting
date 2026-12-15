package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * {@code POST /batches} through the service (003 FR-001, FR-024, with the request checks, replay and
 * take this slice builds), against a real, Flyway-migrated Postgres and stubbed usersgroups and
 * hearing. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"bulkresulting.cp.initial-backoff=1ms", "bulkresulting.submit.enabled=true",
            "bulkresulting.search.max-batch-size=5", "bulkresulting.template-validation.mode=log-only"})
class BatchSubmitIT {

    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final String OTHER_USER = "88888888-8888-4888-8888-888888888888";
    private static final String COURT = "11111111-1111-4111-8111-111111111111";
    private static final String DAY = "2026-12-01";
    private static final int ACCEPTED = 202;
    private static final String CORRELATION = "ui-session-1";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String PROFILE = "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user";
    private static final String HEARING_PATH = "/hearing-query-api/query/api/rest/hearing/hearings/";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));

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
    static void cpBaseUrl(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> baseUrl(WIREMOCK));
        registry.add("authz.http.identity-url-template", () -> baseUrl(WIREMOCK)
                + "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions");
    }

    @BeforeEach
    void resetState() {
        WIREMOCK.resetToDefaultMappings();
        WIREMOCK.resetRequests();
        jdbcClient.sql("DELETE FROM bulk_resulting_hearing").update();
        jdbcClient.sql("DELETE FROM bulk_resulting").update();
        grantSubmitPermission(true);
        WIREMOCK.stubFor(get(urlPathEqualTo(PROFILE)).willReturn(okJson("""
                {"userId": "%s", "firstName": "Ada", "lastName": "Clerk", "email": "not-read@example.invalid"}"""
                .formatted(USER))));
    }

    /**
     * Stubs the authorisation filter's permissions read. The action string mirrors the rule's
     * placeholder in acl/bulkresulting-rules.drl and changes with it once confirmed (CRA-394).
     */
    private static void grantSubmitPermission(final boolean granted) {
        final String permission = granted
                ? "{\"permissionId\": \"" + UUID.randomUUID() + "\", \"object\": \"Bulk resulting for Enforcement\","
                        + " \"action\": \"<to be confirmed>\"}"
                : "{\"permissionId\": \"" + UUID.randomUUID() + "\", \"object\": \"Some Other Object\","
                        + " \"action\": \"<to be confirmed>\"}";
        WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"groups\": [], \"switchableRoles\": [], \"permissions\": [" + permission + "]}")));
    }

    private static UUID hearing(final int n) {
        return UUID.fromString("aaaaaaaa-0000-4000-8000-%012d".formatted(n));
    }

    private static UUID caseOf(final int n, final int c) {
        return UUID.fromString("cccccccc-%04d-4000-8000-%012d".formatted(c, n));
    }

    private static void stubHearing(final int n) {
        WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(n))).willReturn(okJson("""
                {"hearing": {"id": "%s", "courtCentre": {"id": "%s"},
                  "hearingDays": [{"sittingDay": "%sT10:00:00.000Z"}],
                  "prosecutionCases": [
                    {"id": "%s", "defendants": [{"id": "%s", "masterDefendantId": "%s",
                      "personDefendant": {"personDetails": {"firstName": "Not", "lastName": "Logged"}},
                      "offences": [{"id": "%s"}]}]},
                    {"id": "%s", "defendants": [{"id": "%s", "offences": [{"id": "%s"}]}]}]}}"""
                .formatted(hearing(n), COURT, DAY, caseOf(n, 1), UUID.randomUUID(), UUID.randomUUID(),
                        UUID.randomUUID(), caseOf(n, 2), UUID.randomUUID(), UUID.randomUUID()))));
    }

    /**
     * A hearing with an attendance already recorded for its defendant on the day and no draft
     * (synthetic). The attendance field's shape is illustrative, not taken from hearing's contract;
     * the submit reads only the fields 003 names, so it must not change the outcome.
     */
    private static void stubHearingWithAttendance(final int n, final String attendance) {
        final UUID defendant = UUID.randomUUID();
        WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(n))).willReturn(okJson("""
                {"hearing": {"id": "%s", "courtCentre": {"id": "%s"},
                  "hearingDays": [{"sittingDay": "%sT10:00:00.000Z"}],
                  "prosecutionCases": [
                    {"id": "%s", "defendants": [{"id": "%s", "offences": [{"id": "%s"}]}]}],
                  "defendantAttendance": [{"defendantId": "%s",
                    "attendanceDays": [{"day": "%s", "attendanceType": "%s"}]}]}}"""
                .formatted(hearing(n), COURT, DAY, caseOf(n, 1), defendant, UUID.randomUUID(), defendant, DAY,
                        attendance))));
    }

    private static String body(final UUID bulkId, final List<UUID> hearingIds, final String attendance) {
        final String ids = String.join(",", hearingIds.stream().map(id -> "\"" + id + "\"").toList());
        final String attendanceField = attendance == null ? "" : ", \"attendanceType\": \"" + attendance + "\"";
        return """
                {"bulkId": "%s", "courtCentreId": "%s", "hearingDate": "%s", "hearingIds": [%s],
                 "template": [{"lineId": "44444444-4444-4444-8444-444444444441", "childLineIds": [],
                   "resultDefinitionId": "22222222-2222-4222-8222-222222222222", "shortCode": "WDN",
                   "resultLabel": "Withdrawn", "level": "OFFENCE", "category": "F",
                   "autoPopulateBooleanResult": "33333333-3333-4333-8333-333333333333",
                   "prompts": [{"id": "55555555-5555-4555-8555-555555555555", "promptRef": "reason",
                     "label": "Reason", "value": "synthetic value"}]}]%s}"""
                .formatted(bulkId, COURT, DAY, ids, attendanceField);
    }

    private HttpResponse<String> submit(final String user, final String json) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting/batches"))
                .header("CJSCPPUID", user)
                .header("CPPCLIENTCORRELATIONID", CORRELATION)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode json(final HttpResponse<String> response) {
        return MAPPER.readTree(response.body());
    }

    private int batchCount() {
        return jdbcClient.sql("SELECT count(*) FROM bulk_resulting").query(Integer.class).single();
    }

    private void seedInFlight(final UUID holder, final UUID hearingId) {
        jdbcClient.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, status, template_validation_mode)
                        VALUES (:b, :u, 'hash', CAST(:c AS uuid), DATE '2026-12-01', DATE '2026-12-01', '[]'::jsonb,
                                'IN_PROGRESS', 'enforce')""")
                .param("b", holder).param("u", UUID.fromString(OTHER_USER)).param("c", COURT).update();
        jdbcClient.sql("INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, next_attempt_at) "
                        + "VALUES (:b, :h, 'PENDING', now())")
                .param("b", holder).param("h", hearingId).update();
    }

    @Nested
    @DisplayName("Accepted (User Story 1, FR-024)")
    class Accepted {

        @Test
        void submit_of_three_hearings_should_record_the_batch_and_rows_and_answer_202() throws Exception {
            stubHearing(1);
            stubHearing(2);
            stubHearing(3);
            final UUID bulkId = UUID.randomUUID();

            final HttpResponse<String> response = submit(USER, body(bulkId, List.of(hearing(3), hearing(1),
                    hearing(2)), "IN_PERSON"));

            assertThat(response.statusCode()).isEqualTo(202);
            final JsonNode answer = json(response);
            assertThat(answer.get("bulkId").asString()).isEqualTo(bulkId.toString());
            assertThat(answer.get("takenCount").asInt()).isEqualTo(3);
            assertThat(answer.get("notTakenHearingIds")).isEmpty();

            final Map<String, Object> batch = jdbcClient.sql("""
                            SELECT created_by::text AS created_by, court_centre_id::text AS court, hearing_date::text AS
                                   hearing_date, hearing_day::text AS hearing_day, template::text AS template,
                                   attendance_type, court_clerk::text AS clerk, template_validation_mode, status,
                                   hearing_count, not_taken_count, done_count, failed_count, batch_ref, filter,
                                   aec_session, length(request_hash) AS hash_length, created_at IS NOT NULL AS created
                            FROM bulk_resulting WHERE bulk_id = :b""")
                    .param("b", bulkId).query().singleRow();
            assertThat(batch).containsEntry("created_by", USER).containsEntry("court", COURT)
                    .containsEntry("hearing_date", DAY).containsEntry("hearing_day", DAY)
                    .containsEntry("attendance_type", "IN_PERSON").containsEntry("template_validation_mode", "log-only")
                    .containsEntry("status", "IN_PROGRESS").containsEntry("hearing_count", 3)
                    .containsEntry("not_taken_count", 0).containsEntry("done_count", 0).containsEntry("failed_count", 0)
                    .containsEntry("hash_length", 64).containsEntry("created", true);
            assertThat(batch.get("batch_ref")).isNull();
            assertThat(batch.get("filter")).isNull();
            assertThat(batch.get("aec_session")).isNull();
            assertThat(MAPPER.readTree((String) batch.get("clerk")))
                    .isEqualTo(MAPPER.readTree("{\"userId\":\"" + USER + "\",\"firstName\":\"Ada\",\"lastName\":\"Clerk\"}"));
            final JsonNode template = MAPPER.readTree((String) batch.get("template"));
            assertThat(template).hasSize(1);
            assertThat(template.get(0).get("shortCode").asString()).isEqualTo("WDN");
            assertThat(template.get(0).get("autoPopulateBooleanResult").asString())
                    .isEqualTo("33333333-3333-4333-8333-333333333333");
            assertThat(template.get(0).get("prompts").get(0).get("value").asString()).isEqualTo("synthetic value");
            assertThat(template.get(0).has("nonStandaloneAncillaryResult")).isFalse();

            final List<Map<String, Object>> rows = jdbcClient.sql("""
                            SELECT hearing_id::text AS hearing_id, status, array_to_string(case_ids, ',') AS case_ids,
                                   next_attempt_at IS NOT NULL AS due, next_attempt_at <= now() AS due_now, step,
                                   attempt, row_version, taken_by_bulk_id
                            FROM bulk_resulting_hearing WHERE bulk_id = :b ORDER BY hearing_id""")
                    .param("b", bulkId).query().listOfRows();
            assertThat(rows).hasSize(3).allSatisfy(row -> assertThat(row)
                    .containsEntry("status", "PENDING").containsEntry("due", true).containsEntry("due_now", true)
                    .containsEntry("attempt", 0).containsEntry("row_version", 0));
            assertThat(rows.get(0)).containsEntry("hearing_id", hearing(1).toString())
                    .containsEntry("case_ids", caseOf(1, 1) + "," + caseOf(1, 2));
            assertThat(rows.get(0).get("step")).isNull();
            assertThat(rows.get(0).get("taken_by_bulk_id")).isNull();
        }

        @Test
        void submit_without_attendance_should_record_not_present() throws Exception {
            stubHearing(1);
            final UUID bulkId = UUID.randomUUID();

            assertThat(submit(USER, body(bulkId, List.of(hearing(1)), null)).statusCode()).isEqualTo(202);

            assertThat(jdbcClient.sql("SELECT attendance_type FROM bulk_resulting WHERE bulk_id = :b")
                    .param("b", bulkId).query(String.class).single()).isEqualTo("NOT_PRESENT");
        }

        @Test
        void a_mixed_batch_with_and_without_existing_attendance_should_take_every_hearing() throws Exception {
            stubHearingWithAttendance(1, "IN_PERSON");
            stubHearing(2);
            final UUID bulkId = UUID.randomUUID();

            final HttpResponse<String> response = submit(USER, body(bulkId, List.of(hearing(1), hearing(2)),
                    "BY_VIDEO"));

            assertThat(response.statusCode()).isEqualTo(ACCEPTED);
            final JsonNode answer = json(response);
            assertThat(answer.get("takenCount").asInt()).isEqualTo(2);
            assertThat(answer.get("notTakenHearingIds")).isEmpty();
            assertThat(jdbcClient.sql("SELECT attendance_type FROM bulk_resulting WHERE bulk_id = :b")
                    .param("b", bulkId).query(String.class).single()).isEqualTo("BY_VIDEO");
            assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing WHERE bulk_id = :b"
                    + " AND status = 'PENDING'").param("b", bulkId).query(Integer.class).single()).isEqualTo(2);
        }

        @Test
        void submit_should_make_only_reads_each_as_the_submitter_with_the_correlation_id() throws Exception {
            stubHearing(1);

            assertThat(submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null)).statusCode()).isEqualTo(202);

            final List<LoggedRequest> calls = WIREMOCK.findAll(anyRequestedFor(anyUrl()));
            assertThat(calls).isNotEmpty().allSatisfy(call -> {
                assertThat(call.getMethod().getName()).isEqualTo("GET");
                assertThat(call.getHeader("CJSCPPUID")).isEqualTo(USER);
            });
            WIREMOCK.verify(getRequestedFor(urlPathEqualTo(PROFILE))
                    .withHeader("Accept", equalTo("application/vnd.usersgroups.logged-in-user-details+json"))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(CORRELATION)));
            WIREMOCK.verify(getRequestedFor(urlPathEqualTo(HEARING_PATH + hearing(1)))
                    .withHeader("Accept", equalTo("application/vnd.hearing.get.hearing+json"))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(CORRELATION)));
        }
    }

    @Nested
    @DisplayName("Replay (FR-003)")
    class Replay {

        @Test
        void five_replays_should_give_one_batch_and_identical_answers_with_no_call() throws Exception {
            stubHearing(1);
            stubHearing(2);
            final UUID bulkId = UUID.randomUUID();
            final String first = submit(USER, body(bulkId, List.of(hearing(1), hearing(2)), null)).body();
            WIREMOCK.resetRequests();

            for (int i = 0; i < 5; i++) {
                final HttpResponse<String> replay = submit(USER, body(bulkId, List.of(hearing(2), hearing(1)), null));
                assertThat(replay.statusCode()).isEqualTo(202);
                assertThat(json(replay)).isEqualTo(MAPPER.readTree(first));
            }
            assertThat(batchCount()).isOne();
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/(usersgroups|hearing)-query-api/.*/(logged-in-user|hearings/.*)")));
        }

        @Test
        void another_user_or_other_content_should_be_refused_as_reused_and_change_nothing() throws Exception {
            stubHearing(1);
            stubHearing(2);
            final UUID bulkId = UUID.randomUUID();
            submit(USER, body(bulkId, List.of(hearing(1), hearing(2)), null));

            final HttpResponse<String> otherUser = submit(OTHER_USER, body(bulkId, List.of(hearing(1), hearing(2)), null));
            final HttpResponse<String> removed = submit(USER, body(bulkId, List.of(hearing(1)), null));

            for (final HttpResponse<String> refused : List.of(otherUser, removed)) {
                assertThat(refused.statusCode()).isEqualTo(409);
                assertThat(json(refused).get("code").asString()).isEqualTo("BULK_ID_REUSED");
            }
            assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing").query(Integer.class).single())
                    .isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("A hearing is never in two running batches (User Story 4)")
    class NotTaken {

        @Test
        void a_hearing_in_flight_elsewhere_should_be_not_taken_and_name_its_holder() throws Exception {
            stubHearing(1);
            stubHearing(2);
            final UUID holder = UUID.randomUUID();
            seedInFlight(holder, hearing(2));
            final UUID bulkId = UUID.randomUUID();

            final HttpResponse<String> response = submit(USER, body(bulkId, List.of(hearing(1), hearing(2)), null));

            assertThat(response.statusCode()).isEqualTo(202);
            assertThat(json(response).get("takenCount").asInt()).isEqualTo(1);
            assertThat(json(response).get("notTakenHearingIds").get(0).asString()).isEqualTo(hearing(2).toString());
            final Map<String, Object> row = jdbcClient.sql("""
                            SELECT status, taken_by_bulk_id::text AS holder, next_attempt_at IS NULL AS not_due,
                                   cardinality(case_ids) AS cases
                            FROM bulk_resulting_hearing WHERE bulk_id = :b AND hearing_id = :h""")
                    .param("b", bulkId).param("h", hearing(2)).query().singleRow();
            assertThat(row).containsEntry("status", "NOT_TAKEN").containsEntry("holder", holder.toString())
                    .containsEntry("not_due", true).containsEntry("cases", 2);
            assertThat(jdbcClient.sql("SELECT not_taken_count FROM bulk_resulting WHERE bulk_id = :b")
                    .param("b", bulkId).query(Integer.class).single()).isOne();
        }

        @Test
        void every_hearing_in_flight_elsewhere_should_refuse_the_batch_and_replay_the_same_409() throws Exception {
            stubHearing(1);
            seedInFlight(UUID.randomUUID(), hearing(1));
            final UUID bulkId = UUID.randomUUID();

            final HttpResponse<String> refused = submit(USER, body(bulkId, List.of(hearing(1)), null));
            final HttpResponse<String> replay = submit(USER, body(bulkId, List.of(hearing(1)), null));

            assertThat(refused.statusCode()).isEqualTo(409);
            assertThat(json(refused).get("code").asString()).isEqualTo("NO_HEARINGS_TAKEN");
            assertThat(json(refused).get("hearingIds").get(0).asString()).isEqualTo(hearing(1).toString());
            assertThat(replay.statusCode()).isEqualTo(409);
            assertThat(json(replay).get("hearingIds")).isEqualTo(json(refused).get("hearingIds"));
            assertThat(jdbcClient.sql("SELECT status FROM bulk_resulting WHERE bulk_id = :b")
                    .param("b", bulkId).query(String.class).single()).isEqualTo("REFUSED");
        }
    }

    @Nested
    @DisplayName("Refused cleanly, nothing stored (User Story 5)")
    class Refused {

        @Test
        void an_undeclared_property_or_a_repeated_id_or_an_empty_template_should_be_an_invalid_request()
                throws Exception {
            final UUID bulkId = UUID.randomUUID();
            final String undeclared = body(bulkId, List.of(hearing(1)), null).replace("\"bulkId\"",
                    "\"unexpected\": 1, \"bulkId\"");
            final String undeclaredInPrompt = body(bulkId, List.of(hearing(1)), null).replace("\"promptRef\"",
                    "\"unexpected\": 1, \"promptRef\"");
            final String repeated = body(bulkId, List.of(hearing(1), hearing(1)), null);
            final String emptyTemplate = body(bulkId, List.of(hearing(1)), null)
                    .replaceAll("(?s)\"template\": \\[.*]}]", "\"template\": []");

            final String nullChild = body(bulkId, List.of(hearing(1)), null).replace("\"childLineIds\": []",
                    "\"childLineIds\": [null]");
            for (final String json : List.of(undeclared, undeclaredInPrompt, repeated, emptyTemplate, "not json",
                    nullChild)) {
                final HttpResponse<String> response = submit(USER, json);
                assertThat(response.statusCode()).as(json).isEqualTo(400);
                assertThat(json(response).get("code").asString()).isEqualTo("INVALID_REQUEST");
            }
            assertThat(batchCount()).isZero();
        }

        @Test
        void more_hearings_than_the_batch_size_should_be_refused_with_no_call() throws Exception {
            final List<UUID> six = List.of(hearing(1), hearing(2), hearing(3), hearing(4), hearing(5), hearing(6));

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), six, null));

            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(json(response).get("code").asString()).isEqualTo("BATCH_SIZE_EXCEEDED");
            WIREMOCK.verify(0, getRequestedFor(urlPathEqualTo(PROFILE)));
            assertThat(batchCount()).isZero();
        }

        @Test
        void a_non_uuid_user_should_be_unauthenticated() throws Exception {
            final HttpResponse<String> response = submit("not-a-uuid", body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(json(response).get("code").asString()).isEqualTo("UNAUTHENTICATED");
        }

        @Test
        void a_hearing_not_returned_should_be_named_and_nothing_stored() throws Exception {
            stubHearing(1);
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(2))).willReturn(aResponse().withStatus(404)));
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(3))).willReturn(okJson("{}")));

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(),
                    List.of(hearing(3), hearing(1), hearing(2)), null));

            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(json(response).get("code").asString()).isEqualTo("HEARING_NOT_FOUND");
            assertThat(json(response).get("hearingIds").valueStream().map(JsonNode::asString).toList())
                    .containsExactly(hearing(3).toString(), hearing(2).toString());
            assertThat(batchCount()).isZero();
        }

        @Test
        void usersgroups_with_no_answer_should_be_authorisation_unavailable_and_a_refusal_dependency_failed()
                throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(PROFILE)).willReturn(aResponse().withStatus(503)));
            final HttpResponse<String> unavailable = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));
            WIREMOCK.stubFor(get(urlPathEqualTo(PROFILE)).willReturn(aResponse().withStatus(403)));
            final HttpResponse<String> refused = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));
            WIREMOCK.stubFor(get(urlPathEqualTo(PROFILE)).willReturn(okJson("{\"userId\": \"" + USER + "\"}")));
            final HttpResponse<String> incomplete = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));
            WIREMOCK.stubFor(get(urlPathEqualTo(PROFILE)).willReturn(okJson("{\"userId\": \"" + OTHER_USER
                    + "\", \"firstName\": \"Other\", \"lastName\": \"Person\"}")));
            final HttpResponse<String> someoneElse = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertThat(unavailable.statusCode()).isEqualTo(503);
            assertThat(json(unavailable).get("code").asString()).isEqualTo("AUTHORISATION_UNAVAILABLE");
            for (final HttpResponse<String> failed : List.of(refused, incomplete, someoneElse)) {
                assertThat(failed.statusCode()).isEqualTo(502);
                assertThat(json(failed).get("code").asString()).isEqualTo("DEPENDENCY_FAILED");
            }
            assertThat(batchCount()).isZero();
        }

        @ParameterizedTest
        @ValueSource(strings = {
            "{\"hearing\": \"not an object\"}",
            "{\"hearing\": {\"prosecutionCases\": {\"id\": \"x\"}}}",
            "{\"hearing\": {\"prosecutionCases\": [{\"id\": \"cccccccc-0001-4000-8000-000000000001\","
                    + " \"defendants\": {}}]}}",
            "{\"hearing\": {\"prosecutionCases\": [{\"id\": \"cccccccc-0001-4000-8000-000000000001\","
                    + " \"defendants\": [{\"id\": \"dddddddd-0001-4000-8000-000000000001\","
                    + " \"masterDefendantId\": \"not-a-uuid\"}]}]}}"})
        void a_malformed_hearing_answer_should_be_dependency_failed_and_nothing_stored(final String answer)
                throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(1))).willReturn(okJson(answer)));

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertThat(response.statusCode()).isEqualTo(502);
            assertThat(json(response).get("code").asString()).isEqualTo("DEPENDENCY_FAILED");
            assertThat(batchCount()).isZero();
        }

        @Test
        void hearing_refusing_the_submitter_should_be_access_denied_and_nothing_stored() throws Exception {
            stubHearing(1);
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(2))).willReturn(aResponse().withStatus(403)));

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1),
                    hearing(2)), null));

            assertThat(response.statusCode()).isEqualTo(403);
            assertThat(json(response).get("code").asString()).isEqualTo("DEPENDENCY_ACCESS_DENIED");
            assertThat(batchCount()).isZero();
        }
    }

    @Nested
    @DisplayName("Concurrent submits (User Story 4, FR-003, FR-020)")
    class Concurrent {

        @Test
        void overlapping_submits_should_take_each_hearing_exactly_once() throws Exception {
            final List<UUID> ids = List.of(hearing(1), hearing(2), hearing(3), hearing(4), hearing(5));
            for (int n = 1; n <= 5; n++) {
                stubHearing(n);
            }
            final List<UUID> bulkIds = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

            final List<HttpResponse<String>> responses = parallel(bulkIds.stream()
                    .map(bulkId -> body(bulkId, ids, null)).toList(), USER);

            int taken = 0;
            for (final HttpResponse<String> response : responses) {
                assertThat(response.statusCode()).isIn(202, 409);
                if (response.statusCode() == ACCEPTED) {
                    taken += json(response).get("takenCount").asInt();
                }
            }
            assertThat(taken).isEqualTo(5);
            assertThat(jdbcClient.sql("SELECT count(DISTINCT hearing_id) FROM bulk_resulting_hearing WHERE status = "
                    + "'PENDING'").query(Integer.class).single()).isEqualTo(5);
            assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing WHERE status = 'PENDING'")
                    .query(Integer.class).single()).isEqualTo(5);
            assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing").query(Integer.class).single())
                    .isEqualTo(15);
        }

        @Test
        void concurrent_submits_with_one_bulk_id_should_make_one_batch() throws Exception {
            stubHearing(1);
            stubHearing(2);
            final UUID bulkId = UUID.randomUUID();
            final String same = body(bulkId, List.of(hearing(1), hearing(2)), null);
            final String other = body(bulkId, List.of(hearing(1)), null);

            final List<HttpResponse<String>> responses = parallel(List.of(same, same, other), USER);

            assertThat(batchCount()).isOne();
            final List<Integer> statuses = responses.stream().map(HttpResponse::statusCode).toList();
            assertThat(statuses).allMatch(status -> status == 202 || status == 409);
            assertThat(responses.stream().filter(response -> response.statusCode() == 409)
                    .map(response -> json(response).get("code").asString())).allMatch("BULK_ID_REUSED"::equals);
            assertThat(responses.stream().filter(response -> response.statusCode() == 202).map(BatchSubmitIT::json)
                    .distinct()).hasSize(1);
        }

        private List<HttpResponse<String>> parallel(final List<String> bodies, final String user) throws Exception {
            try (java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors
                    .newVirtualThreadPerTaskExecutor()) {
                final java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
                final List<java.util.concurrent.Future<HttpResponse<String>>> futures = bodies.stream()
                        .map(json -> executor.submit(() -> {
                            start.await();
                            return submit(user, json);
                        })).toList();
                start.countDown();
                final List<HttpResponse<String>> responses = new java.util.ArrayList<>();
                for (final java.util.concurrent.Future<HttpResponse<String>> future : futures) {
                    responses.add(future.get());
                }
                return responses;
            }
        }
    }

    @Test
    void submit_should_log_no_user_id_name_prompt_value_or_correlation_id() {
        stubHearing(1);
        WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(2))).willReturn(aResponse().withStatus(404)));

        final List<String> lines = CapturedLogs.during(() -> {
            submitQuietly(body(UUID.randomUUID(), List.of(hearing(1)), "IN_PERSON"));
            submitQuietly(body(UUID.randomUUID(), List.of(hearing(2)), null));
            return null;
        });

        assertThat(lines).isNotEmpty().noneMatch(line -> line.contains(USER) || line.contains("Ada")
                || line.contains("Clerk") || line.contains("synthetic value") || line.contains(CORRELATION)
                || line.contains("Logged"));
    }

    private void submitQuietly(final String json) {
        try {
            submit(USER, json);
        } catch (final IOException | InterruptedException failed) {
            throw new IllegalStateException(failed);
        }
    }

    @Nested
    @DisplayName("Submit needs the Bulk resulting for Enforcement permission (FR-036a)")
    class Permission {

        @Test
        void a_caller_without_the_permission_should_be_refused_403_with_no_call_and_nothing_stored()
                throws Exception {
            grantSubmitPermission(false);
            stubHearing(1);

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertThat(response.statusCode()).isEqualTo(403);
            assertThat(batchCount()).isZero();
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/(usersgroups|hearing)-query-api/.*/(logged-in-user|hearings/.*)")));
        }

        @Test
        void a_permissions_read_with_no_answer_should_be_refused_403_by_the_filter() throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(aResponse().withStatus(503)));
            stubHearing(1);

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertThat(response.statusCode()).isEqualTo(403);
            assertThat(batchCount()).isZero();
            WIREMOCK.verify(0, getRequestedFor(urlPathEqualTo(PROFILE)));
        }
    }
}

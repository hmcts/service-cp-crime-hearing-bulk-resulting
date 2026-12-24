package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.github.tomakehurst.wiremock.WireMockServer;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
 * The support reads, {@code GET /batches/{bulkId}} and {@code GET /batches?court&days} (003 FR-026 to
 * FR-028, User Story 6), and User Story 4 scenario 4 (a NOT_TAKEN row hides nothing, counts in no banner
 * and decides no label), against batches seeded in a real, Flyway-migrated Postgres. The reads make no
 * Common Platform call: the WireMock journal stays empty. Every fixture is synthetic.
 *
 * <p>The authorisation filter is on: each caller holds the "Bulk resulting for Enforcement" permission,
 * granted by usersgroups' permissions read, which is served by a WireMock server of its own so the
 * Common Platform journal shows only what the endpoint itself called (User Story 7 and its
 * "Second Line Support" rule are pinned in {@code AuthorisationIT}).</p>
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"bulkresulting.cp.initial-backoff=1ms", "bulkresulting.search.candidate-cache-ttl=0s"})
class BatchReadsIT {

    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final String OTHER_USER = "88888888-8888-4888-8888-888888888888";
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID OTHER_COURT = UUID.fromString("11111111-1111-4111-8111-999999999999");
    private static final UUID MIXED = UUID.fromString("b1000000-0000-4000-8000-000000000001");
    private static final UUID REFUSED = UUID.fromString("b1000000-0000-4000-8000-000000000002");
    private static final UUID HOLDER = UUID.fromString("b1000000-0000-4000-8000-000000000003");
    private static final UUID H1 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final UUID H2 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000002");
    private static final UUID H3 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000003");
    private static final UUID C1 = UUID.fromString("cccccccc-0000-4000-8000-000000000001");
    private static final UUID C2 = UUID.fromString("cccccccc-0000-4000-8000-000000000002");
    private static final OffsetDateTime CREATED = OffsetDateTime.of(2026, 12, 1, 9, 0, 0, 0, ZoneOffset.UTC);
    private static final OffsetDateTime CHANGED = CREATED.plusMinutes(5);
    private static final String CLERK_FIRST = "Markerfirstname";
    private static final String CLERK_LAST = "Markerlastname";
    private static final String PROMPT_VALUE = "MARKER-PROMPT-VALUE";
    private static final String TEMPLATE = """
            [{"lineId": "44444444-4444-4444-8444-444444444441", "childLineIds": [],
              "resultDefinitionId": "22222222-2222-4222-8222-222222222222", "shortCode": "WDN",
              "resultLabel": "Withdrawn", "level": "OFFENCE", "category": "F",
              "prompts": [{"id": "55555555-5555-4555-8555-555555555555", "promptRef": "reason", "label": "Reason",
                           "value": "%s"}]},
             {"lineId": "44444444-4444-4444-8444-444444444442", "childLineIds": [],
              "resultDefinitionId": "22222222-2222-4222-8222-222222222223", "shortCode": "TEXT",
              "resultLabel": "Text", "level": "OFFENCE", "category": "A", "prompts": []}]"""
            .formatted(PROMPT_VALUE);
    private static final String CODE = "code";
    private static final String CORRUPTED = "The stored batch is corrupted and cannot be read: ";
    private static final String CONTACT = ". Contact support with batch reference ";
    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));

    /** usersgroups' permissions read for the authorisation filter, apart from the endpoint's own calls. */
    static final WireMockServer USERSGROUPS = new WireMockServer(wireMockOptions());

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient jdbcClient;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void startWireMock() {
        WIREMOCK.start();
        USERSGROUPS.start();
    }

    @AfterAll
    static void stopWireMock() {
        USERSGROUPS.stop();
        WIREMOCK.stop();
    }

    @DynamicPropertySource
    static void cpBaseUrl(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> baseUrl(WIREMOCK));
        registry.add("authz.http.identity-url-template", () -> baseUrl(USERSGROUPS) + PERMISSIONS);
    }

    @BeforeEach
    void resetState() {
        WIREMOCK.resetToDefaultMappings();
        WIREMOCK.resetRequests();
        USERSGROUPS.resetAll();
        USERSGROUPS.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(okJson("""
                {"groups": [], "switchableRoles": [], "permissions": [{"permissionId":
                  "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", "object": "Bulk resulting for Enforcement",
                  "action": "Home page link"}]}""")));
        jdbcClient.sql("DELETE FROM bulk_resulting_hearing").update();
        jdbcClient.sql("DELETE FROM bulk_resulting").update();
    }

    /** A batch created at a given time, with the counts given. */
    private void batch(final UUID bulkId, final UUID court, final OffsetDateTime createdAt, final String status,
                       final String attendance, final String mode, final int hearingCount, final int notTakenCount,
                       final UUID batchRef) {
        jdbcClient.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, created_at, request_hash, court_centre_id,
                                                    hearing_day, hearing_date, template, attendance_type, court_clerk,
                                                    template_validation_mode, batch_ref, status, hearing_count,
                                                    not_taken_count)
                        VALUES (:b, :u, :c, 'hash', :court, DATE '2026-12-01', DATE '2026-12-01',
                                CAST(:template AS jsonb), :attendance, CAST(:clerk AS jsonb), :mode, :ref, :status,
                                :hearings, :notTaken)""")
                .param("b", bulkId).param("u", UUID.fromString(USER)).param("c", createdAt).param("court", court)
                .param("template", TEMPLATE).param("attendance", attendance)
                .param("clerk", "{\"userId\": \"%s\", \"firstName\": \"%s\", \"lastName\": \"%s\"}"
                        .formatted(USER, CLERK_FIRST, CLERK_LAST))
                .param("mode", mode).param("ref", batchRef).param("status", status)
                .param("hearings", hearingCount).param("notTaken", notTakenCount).update();
    }

    /** A batch at the court created the given number of minutes before now, by the database's clock. */
    private void batchMinutesAgo(final UUID bulkId, final UUID court, final int minutes) {
        batch(bulkId, court, CREATED, "IN_PROGRESS", "IN_PERSON", "enforce", 2, 1, null);
        jdbcClient.sql("UPDATE bulk_resulting SET created_at = now() - make_interval(mins => :m) WHERE bulk_id = :b")
                .param("m", minutes).param("b", bulkId).update();
    }

    private void row(final UUID bulkId, final UUID hearingId, final String status, final List<UUID> caseIds,
                     final UUID takenBy, final String step, final String failureCode) {
        jdbcClient.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, case_ids, status, taken_by_bulk_id, step,
                                                            failure_code, failure_detail, updated_at)
                        VALUES (:b, :h, CAST(:cases AS uuid[]), :s, :t, :step, :code, 'internal detail', :u)""")
                .param("b", bulkId).param("h", hearingId)
                .param("cases", "{" + String.join(",", caseIds.stream().map(UUID::toString).toList()) + "}")
                .param("s", status).param("t", takenBy).param("step", step).param("code", failureCode)
                .param("u", CHANGED).update();
    }

    private void seedMixed() {
        batch(MIXED, COURT, CREATED, "IN_PROGRESS", "IN_PERSON", "log-only", 3, 1, null);
        // Inserted out of hearing id order: the read orders the rows.
        row(MIXED, H3, "NOT_TAKEN", List.of(C1), HOLDER, null, null);
        row(MIXED, H2, "TECHNICAL_FAILURE", List.of(), null, "SHARE_SENT", "SYNTHETIC_CODE");
        row(MIXED, H1, "PENDING", List.of(C1, C2), null, null, null);
    }

    private void seedRefused() {
        batch(REFUSED, COURT, CREATED, "REFUSED", null, "enforce", 2, 2, null);
        row(REFUSED, H2, "NOT_TAKEN", List.of(C2), HOLDER, null, null);
        row(REFUSED, H1, "NOT_TAKEN", List.of(), HOLDER, null, null);
    }

    private HttpResponse<String> read(final String user, final String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting" + path))
                .header("CJSCPPUID", user).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode json(final HttpResponse<String> response) {
        return MAPPER.readTree(response.body());
    }

    private static List<String> texts(final JsonNode array) {
        return array.valueStream().map(JsonNode::asString).toList();
    }

    private void assertNoCommonPlatformCall() {
        assertThat(WIREMOCK.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    private static void assertNoClerkNameOrPromptValue(final HttpResponse<String> response) {
        assertThat(response.body()).doesNotContain(CLERK_FIRST).doesNotContain(CLERK_LAST)
                .doesNotContain(PROMPT_VALUE).doesNotContain("internal detail");
    }

    private static void assertProblem(final HttpResponse<String> response, final int status, final String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(json(response).get(CODE).asString()).isEqualTo(code);
    }

    @Nested
    @DisplayName("GET /batches/{bulkId} (FR-026)")
    class Detail {

        @Test
        void a_mixed_batch_should_be_returned_as_recorded_with_its_rows_by_hearing_id() throws Exception {
            seedMixed();

            final HttpResponse<String> response = read(OTHER_USER, "/batches/" + MIXED);

            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            final JsonNode body = json(response);
            assertThat(body.get("bulkId").asString()).isEqualTo(MIXED.toString());
            assertThat(Instant.parse(body.get("createdAt").asString())).isEqualTo(CREATED.toInstant());
            assertThat(body.get("createdBy").asString()).isEqualTo(USER);
            assertThat(body.get("courtCentreId").asString()).isEqualTo(COURT.toString());
            assertThat(body.get("hearingDate").asString()).isEqualTo("2026-12-01");
            assertThat(body.get("status").asString()).isEqualTo("IN_PROGRESS");
            assertThat(body.get("attendanceType").asString()).isEqualTo("IN_PERSON");
            assertThat(body.get("templateValidationMode").asString()).isEqualTo("log-only");
            assertThat(texts(body.get("resultShortCodes"))).containsExactly("WDN", "TEXT");
            assertThat(body.get("takenCount").asInt()).isEqualTo(2);
            assertThat(body.get("notTakenCount").asInt()).isEqualTo(1);
            assertThat(body.propertyNames()).containsExactlyInAnyOrder("bulkId", "createdAt", "createdBy",
                    "courtCentreId", "hearingDate", "status", "attendanceType", "templateValidationMode",
                    "resultShortCodes", "takenCount", "notTakenCount", "hearings");

            final List<JsonNode> rows = body.get("hearings").valueStream().toList();
            assertThat(rows).extracting(row -> row.get("hearingId").asString())
                    .containsExactly(H1.toString(), H2.toString(), H3.toString());
            assertThat(rows).allSatisfy(row ->
                    assertThat(Instant.parse(row.get("updatedAt").asString())).isEqualTo(CHANGED.toInstant()));
            assertThat(rows.get(0).propertyNames()).containsExactlyInAnyOrder("hearingId", "status", "caseIds",
                    "updatedAt");
            assertThat(rows.get(0).get("status").asString()).isEqualTo("PENDING");
            assertThat(texts(rows.get(0).get("caseIds"))).containsExactly(C1.toString(), C2.toString());
            assertThat(rows.get(1).propertyNames()).containsExactlyInAnyOrder("hearingId", "status", "caseIds",
                    "step", "failureCode", "updatedAt");
            assertThat(rows.get(1).get("status").asString()).isEqualTo("TECHNICAL_FAILURE");
            assertThat(rows.get(1).get("step").asString()).isEqualTo("SHARE_SENT");
            assertThat(rows.get(1).get("failureCode").asString()).isEqualTo("SYNTHETIC_CODE");
            assertThat(rows.get(1).get("caseIds")).isEmpty();
            assertThat(rows.get(2).propertyNames()).containsExactlyInAnyOrder("hearingId", "status", "caseIds",
                    "takenByBulkId", "updatedAt");
            assertThat(rows.get(2).get("status").asString()).isEqualTo("NOT_TAKEN");
            assertThat(rows.get(2).get("takenByBulkId").asString()).isEqualTo(HOLDER.toString());
            assertThat(texts(rows.get(2).get("caseIds"))).containsExactly(C1.toString());
            assertNoClerkNameOrPromptValue(response);
            assertNoCommonPlatformCall();
            USERSGROUPS.verify(getRequestedFor(urlPathEqualTo(PERMISSIONS)).withHeader("CJSCPPUID", equalTo(OTHER_USER)));
        }

        @Test
        void a_row_withdrawn_by_the_retired_access_recheck_should_still_read_with_its_code() throws Exception {
            // PERMISSION_WITHDRAWN is no longer produced (004 FR-018, dev team decision, 23 Dec 2026), but rows
            // recorded before then keep it and stay readable as recorded (api 0.4.0: failureCode is the stored code).
            final UUID withdrawn = UUID.randomUUID();
            batch(withdrawn, COURT, CREATED, "FAILED", "IN_PERSON", "enforce", 1, 0, null);
            row(withdrawn, H1, "NOT_ELIGIBLE", List.of(C1), null, null, "PERMISSION_WITHDRAWN");

            final HttpResponse<String> response = read(OTHER_USER, "/batches/" + withdrawn);

            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            final JsonNode row = json(response).get("hearings").get(0);
            assertThat(row.get("status").asString()).isEqualTo("NOT_ELIGIBLE");
            assertThat(row.get("failureCode").asString()).isEqualTo("PERMISSION_WITHDRAWN");
            assertNoClerkNameOrPromptValue(response);
        }

        @Test
        void a_wholly_refused_batch_with_no_attendance_stored_should_read_as_not_present() throws Exception {
            seedRefused();

            final HttpResponse<String> response = read(USER, "/batches/" + REFUSED);

            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            final JsonNode body = json(response);
            assertThat(body.get("status").asString()).isEqualTo("REFUSED");
            assertThat(body.get("attendanceType").asString()).isEqualTo("NOT_PRESENT");
            assertThat(body.get("templateValidationMode").asString()).isEqualTo("enforce");
            assertThat(body.get("takenCount").asInt()).isZero();
            assertThat(body.get("notTakenCount").asInt()).isEqualTo(2);
            final List<JsonNode> rows = body.get("hearings").valueStream().toList();
            assertThat(rows).extracting(row -> row.get("hearingId").asString())
                    .containsExactly(H1.toString(), H2.toString());
            assertThat(rows).allSatisfy(row -> {
                assertThat(row.propertyNames()).containsExactlyInAnyOrder("hearingId", "status", "caseIds",
                        "takenByBulkId", "updatedAt");
                assertThat(row.get("status").asString()).isEqualTo("NOT_TAKEN");
                assertThat(row.get("takenByBulkId").asString()).isEqualTo(HOLDER.toString());
            });
            assertThat(rows.get(0).get("caseIds")).isEmpty();
            assertNoClerkNameOrPromptValue(response);
            assertNoCommonPlatformCall();
        }

        @Test
        void an_unknown_bulk_id_should_be_404_batch_not_found() throws Exception {
            seedMixed();

            assertProblem(read(USER, "/batches/" + UUID.randomUUID()), 404, "BATCH_NOT_FOUND");
            assertNoCommonPlatformCall();
        }

        @Test
        void a_bulk_id_that_is_not_a_uuid_should_be_an_invalid_request() throws Exception {
            assertProblem(read(USER, "/batches/not-a-uuid"), 400, "INVALID_REQUEST");
        }

        @Test
        void a_caller_that_is_not_a_user_id_should_be_unauthenticated_before_the_bulk_id_is_read() throws Exception {
            assertProblem(read("not-a-uuid", "/batches/not-a-uuid"), 401, "UNAUTHENTICATED");
            assertProblem(read("not-a-uuid", "/batches/" + MIXED), 401, "UNAUTHENTICATED");
        }

        @Test
        void a_stored_status_the_contract_does_not_define_should_be_503_with_an_error_naming_only_the_reference_and_column()
                throws Exception {
            final UUID reference = UUID.fromString("f0000000-0000-4000-8000-000000000009");
            batch(MIXED, COURT, CREATED, "IN_PROGRESS", "IN_PERSON", "enforce", 1, 0, reference);
            row(MIXED, H1, "SLOTS_UNAVAILABLE", List.of(C1), null, null, null);

            final HttpResponse<String> response;
            final List<ILoggingEvent> events;
            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                response = read(USER, "/batches/" + MIXED);
                events = capture.quietEvents();
            }

            assertProblem(response, 503, "BATCH_DATA_CORRUPTED");
            assertThat(json(response).get("detail").asString()).isEqualTo(CORRUPTED
                    + "bulk_resulting_hearing.status holds a value the contract does not define" + CONTACT + reference);
            assertThat(response.body()).doesNotContain("SLOTS_UNAVAILABLE").doesNotContain(H1.toString())
                    .doesNotContain(MIXED.toString());
            assertThat(events).filteredOn(event -> event.getLevel() == Level.ERROR)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .anySatisfy(line -> assertThat(line).contains(reference.toString())
                            .contains("bulk_resulting_hearing.status"));
            assertThat(events).extracting(ILoggingEvent::getFormattedMessage).noneMatch(line ->
                    line.contains(MIXED.toString()) || line.contains(H1.toString()) || line.contains(C1.toString())
                            || line.contains(USER));
        }
    }

    @Nested
    @DisplayName("GET /batches?court&days (FR-027)")
    class Listing {

        private static final UUID LOW = UUID.fromString("7fffffff-ffff-4fff-bfff-ffffffffffff");
        private static final UUID HIGH = UUID.fromString("80000000-0000-4000-8000-000000000000");

        private List<String> listed(final String query) throws Exception {
            final HttpResponse<String> response = read(OTHER_USER, "/batches?" + query);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertNoClerkNameOrPromptValue(response);
            return json(response).get("batches").valueStream().map(batch -> batch.get("bulkId").asString())
                    .toList();
        }

        private UUID id(final int n) {
            return UUID.fromString("b2000000-0000-4000-8000-%012d".formatted(n));
        }

        /** Batches at the court over 40 days, two created at the same moment, and one at another court. */
        private void seedFortyDays() {
            batchMinutesAgo(id(1), COURT, 60);
            // Created together: PostgreSQL orders uuid by unsigned bytes, so HIGH follows LOW there.
            batchMinutesAgo(HIGH, COURT, 2 * 24 * 60);
            batchMinutesAgo(LOW, COURT, 2 * 24 * 60);
            jdbcClient.sql("UPDATE bulk_resulting SET created_at = (SELECT created_at FROM bulk_resulting"
                    + " WHERE bulk_id = :low) WHERE bulk_id = :high").param("low", LOW).param("high", HIGH).update();
            batchMinutesAgo(id(3), COURT, 3 * 24 * 60);
            batchMinutesAgo(id(4), COURT, 7 * 24 * 60 - 1);
            batchMinutesAgo(id(5), COURT, 7 * 24 * 60 + 1);
            batchMinutesAgo(id(6), COURT, 20 * 24 * 60);
            batchMinutesAgo(id(7), COURT, 35 * 24 * 60);
            batchMinutesAgo(id(8), COURT, 40 * 24 * 60);
            batchMinutesAgo(id(9), OTHER_COURT, 60);
        }

        @Test
        void the_last_7_days_should_be_listed_newest_first_then_by_bulk_id() throws Exception {
            seedFortyDays();

            assertThat(listed("court=" + COURT + "&days=7")).containsExactly(id(1).toString(), LOW.toString(),
                    HIGH.toString(), id(3).toString(), id(4).toString());
            assertNoCommonPlatformCall();
        }

        @Test
        void without_days_the_last_30_days_should_be_listed() throws Exception {
            seedFortyDays();

            assertThat(listed("court=" + COURT)).containsExactly(id(1).toString(), LOW.toString(), HIGH.toString(),
                    id(3).toString(), id(4).toString(), id(5).toString(), id(6).toString());
        }

        @Test
        void ninety_days_should_list_every_batch_at_the_court_and_none_at_another() throws Exception {
            seedFortyDays();

            assertThat(listed("court=" + COURT + "&days=90")).hasSize(9).doesNotContain(id(9).toString());
            assertThat(listed("court=" + OTHER_COURT + "&days=1")).containsExactly(id(9).toString());
            assertThat(listed("court=" + UUID.randomUUID())).isEmpty();
        }

        @Test
        void each_batch_should_carry_its_summary_and_no_more() throws Exception {
            seedRefused();

            final HttpResponse<String> response = read(USER, "/batches?court=" + COURT + "&days=90");

            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            final JsonNode batch = json(response).get("batches").get(0);
            assertThat(batch.propertyNames()).containsExactlyInAnyOrder("bulkId", "createdAt", "createdBy",
                    "hearingDate", "status", "takenCount", "notTakenCount");
            assertThat(batch.get("bulkId").asString()).isEqualTo(REFUSED.toString());
            assertThat(Instant.parse(batch.get("createdAt").asString())).isEqualTo(CREATED.toInstant());
            assertThat(batch.get("createdBy").asString()).isEqualTo(USER);
            assertThat(batch.get("hearingDate").asString()).isEqualTo("2026-12-01");
            assertThat(batch.get("status").asString()).isEqualTo("REFUSED");
            assertThat(batch.get("takenCount").asInt()).isZero();
            assertThat(batch.get("notTakenCount").asInt()).isEqualTo(2);
            assertNoClerkNameOrPromptValue(response);
            assertNoCommonPlatformCall();
        }

        @ParameterizedTest
        @ValueSource(strings = {"days=0", "days=91", "days=-1", "days=seven", "court=not-a-uuid", "court=",
            "court=%s&days=0", "court=%s&days=91", "court=%s&days=seven"})
        void a_bad_court_or_days_should_be_an_invalid_filter(final String query) throws Exception {
            seedFortyDays();

            assertProblem(read(USER, "/batches?" + query.formatted(COURT)), 400, "INVALID_FILTER");
            assertNoCommonPlatformCall();
        }

        @Test
        void a_caller_that_is_not_a_user_id_should_be_unauthenticated_before_the_filter_is_read() throws Exception {
            assertProblem(read("not-a-uuid", "/batches?days=0"), 401, "UNAUTHENTICATED");
        }
    }

    @Nested
    @DisplayName("A stored batch holding data the contract does not define is 503 BATCH_DATA_CORRUPTED (FR-028)")
    class Corrupted {

        private static final UUID REFERENCE = UUID.fromString("f1000000-0000-4000-8000-000000000009");

        /** The checks that stop most undefined values being stored are lifted, so the reads can be shown them. */
        @BeforeEach
        void liftChecks() {
            jdbcClient.sql("ALTER TABLE bulk_resulting DROP CONSTRAINT bulk_resulting_status_check,"
                    + " DROP CONSTRAINT bulk_resulting_template_validation_mode_check").update();
            jdbcClient.sql("ALTER TABLE bulk_resulting_hearing DROP CONSTRAINT bulk_resulting_hearing_step_check")
                    .update();
        }

        @AfterEach
        void restoreChecks() {
            jdbcClient.sql("DELETE FROM bulk_resulting_hearing").update();
            jdbcClient.sql("DELETE FROM bulk_resulting").update();
            jdbcClient.sql("""
                    ALTER TABLE bulk_resulting
                        ADD CONSTRAINT bulk_resulting_status_check
                            CHECK (status IN ('IN_PROGRESS', 'COMPLETED', 'PARTIAL', 'FAILED', 'REFUSED')),
                        ADD CONSTRAINT bulk_resulting_template_validation_mode_check
                            CHECK (template_validation_mode IN ('enforce', 'log-only', 'off'))""").update();
            jdbcClient.sql("""
                    ALTER TABLE bulk_resulting_hearing ADD CONSTRAINT bulk_resulting_hearing_step_check
                        CHECK (step IS NULL OR step IN ('READ', 'DRAFT_SENT', 'DRAFT_SAVED', 'ATTENDANCE_SENT',
                                                        'SHARE_SENT'))""").update();
        }

        /** A readable batch at the court, created now by the database's clock, with one taken row. */
        private void seedReadable(final UUID batchRef) {
            batch(MIXED, COURT, CREATED, "IN_PROGRESS", "IN_PERSON", "enforce", 1, 0, batchRef);
            jdbcClient.sql("UPDATE bulk_resulting SET created_at = now() WHERE bulk_id = :b").param("b", MIXED).update();
            row(MIXED, H1, "PENDING", List.of(C1), null, null, null);
        }

        private void corrupt(final String update) {
            jdbcClient.sql(update).update();
        }

        /**
         * 503 {@code BATCH_DATA_CORRUPTED} whose detail gives the reason and the batch reference, no stored
         * value or other id in the body, and an ERROR line naming the reference and the column; no log
         * line names the bulkId, the hearing, the case or the user. When the reference is not the bulkId
         * (a batch_ref was generated, so the bulkId is withheld, FR-033a), neither the body nor any log
         * line names the bulkId.
         */
        private void assertCorrupted(final String path, final String reason, final String reference)
                throws Exception {
            final HttpResponse<String> response;
            final List<ILoggingEvent> events;
            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                response = read(USER, path);
                events = capture.quietEvents();
            }

            assertProblem(response, 503, "BATCH_DATA_CORRUPTED");
            assertThat(json(response).get("detail").asString()).isEqualTo(CORRUPTED + reason + CONTACT + reference);
            assertThat(response.body()).doesNotContain(H1.toString()).doesNotContain(C1.toString());
            final String column = reason.substring(0, reason.indexOf(' '));
            assertThat(events).filteredOn(event -> event.getLevel() == Level.ERROR)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .anySatisfy(line -> assertThat(line).contains(reference).contains(column));
            assertThat(events).extracting(ILoggingEvent::getFormattedMessage).noneMatch(line ->
                    line.contains(H1.toString()) || line.contains(C1.toString()) || line.contains(USER));
            if (!MIXED.toString().equals(reference)) {
                assertThat(response.body()).doesNotContain(MIXED.toString());
                assertThat(events).extracting(ILoggingEvent::getFormattedMessage)
                        .noneMatch(line -> line.contains(MIXED.toString()));
            }
            assertNoCommonPlatformCall();
        }

        @ParameterizedTest(name = "{1}")
        @CsvSource(delimiter = '|', value = {
            "UPDATE bulk_resulting SET status = 'PAUSED'"
                + "| bulk_resulting.status holds a value the contract does not define",
            "UPDATE bulk_resulting SET attendance_type = 'SOMETIMES'"
                + "| bulk_resulting.attendance_type holds a value the contract does not define",
            "UPDATE bulk_resulting SET template_validation_mode = 'strict'"
                + "| bulk_resulting.template_validation_mode holds a value the contract does not define",
            "UPDATE bulk_resulting SET not_taken_count = -1"
                + "| bulk_resulting.not_taken_count is negative",
            "UPDATE bulk_resulting SET hearing_count = 0, not_taken_count = 1"
                + "| bulk_resulting.hearing_count is less than not_taken_count",
            "UPDATE bulk_resulting SET hearing_count = -1, not_taken_count = 0"
                + "| bulk_resulting.hearing_count is negative",
            "UPDATE bulk_resulting SET hearing_count = -2147483648, not_taken_count = 1"
                + "| bulk_resulting.hearing_count is negative",
            "UPDATE bulk_resulting SET hearing_count = 2147483647, not_taken_count = -1"
                + "| bulk_resulting.not_taken_count is negative",
            "UPDATE bulk_resulting SET template = '[{\"lineId\": \"44444444-4444-4444-8444-444444444441\"}]'"
                + "| bulk_resulting.template line at index 0 has no shortCode",
            "UPDATE bulk_resulting SET template = '{}'"
                + "| bulk_resulting.template is not an array of template lines",
            "UPDATE bulk_resulting_hearing SET status = 'SLOTS_UNAVAILABLE'"
                + "| bulk_resulting_hearing.status holds a value the contract does not define",
            "UPDATE bulk_resulting_hearing SET step = 'RESERVED'"
                + "| bulk_resulting_hearing.step holds a value the contract does not define",
            "UPDATE bulk_resulting_hearing SET status = 'NOT_TAKEN'"
                + "| bulk_resulting_hearing.taken_by_bulk_id holds no value for a NOT_TAKEN row",
            "UPDATE bulk_resulting_hearing SET case_ids = ARRAY[NULL]::uuid[]"
                + "| bulk_resulting_hearing.case_ids holds a null case id",
            "UPDATE bulk_resulting_hearing SET case_ids = ARRAY[ARRAY[case_ids[1]]]"
                + "| bulk_resulting_hearing.case_ids is not a one-dimensional array of case ids"})
        void the_batch_read_should_be_503_batch_data_corrupted(final String update, final String reason)
                throws Exception {
            seedReadable(REFERENCE);
            corrupt(update);

            assertCorrupted("/batches/" + MIXED, reason, REFERENCE.toString());
            assertThat(read(USER, "/batches/" + MIXED).body()).doesNotContain(MIXED.toString());
        }

        @ParameterizedTest(name = "{1}")
        @CsvSource(delimiter = '|', value = {
            "UPDATE bulk_resulting SET status = 'PAUSED'"
                + "| bulk_resulting.status holds a value the contract does not define",
            "UPDATE bulk_resulting SET not_taken_count = -1"
                + "| bulk_resulting.not_taken_count is negative",
            "UPDATE bulk_resulting SET hearing_count = 0, not_taken_count = 1"
                + "| bulk_resulting.hearing_count is less than not_taken_count",
            "UPDATE bulk_resulting SET hearing_count = -1, not_taken_count = 0"
                + "| bulk_resulting.hearing_count is negative",
            "UPDATE bulk_resulting SET hearing_count = -2147483648, not_taken_count = 1"
                + "| bulk_resulting.hearing_count is negative",
            "UPDATE bulk_resulting SET hearing_count = 2147483647, not_taken_count = -1"
                + "| bulk_resulting.not_taken_count is negative"})
        void the_batches_at_court_read_should_be_503_batch_data_corrupted(final String update, final String reason)
                throws Exception {
            seedReadable(REFERENCE);
            corrupt(update);

            assertCorrupted("/batches?court=" + COURT, reason, REFERENCE.toString());
            assertThat(read(USER, "/batches?court=" + COURT).body()).doesNotContain(MIXED.toString());
        }

        @Test
        @DisplayName("A batch with no batch_ref is referred to by its bulkId, its only reference (FR-033a)")
        void a_batch_with_no_generated_reference_should_be_referred_to_by_its_bulk_id() throws Exception {
            seedReadable(null);
            corrupt("UPDATE bulk_resulting SET status = 'PAUSED'");

            final HttpResponse<String> response = read(USER, "/batches/" + MIXED);

            assertProblem(response, 503, "BATCH_DATA_CORRUPTED");
            assertThat(json(response).get("detail").asString()).isEqualTo(CORRUPTED
                    + "bulk_resulting.status holds a value the contract does not define" + CONTACT + MIXED);
        }
    }

    @Nested
    @DisplayName("The batch store lost (FR-030: a store failure is 503, never a 500 or an empty answer)")
    class StoreLost {

        @Test
        void both_reads_should_be_503_dependency_unavailable_while_the_batch_table_is_gone() throws Exception {
            seedMixed();
            final HttpResponse<String> detail;
            final HttpResponse<String> list;
            jdbcClient.sql("ALTER TABLE bulk_resulting RENAME TO bulk_resulting_lost").update();
            try {
                detail = read(USER, "/batches/" + MIXED);
                list = read(USER, "/batches?court=" + COURT);
            } finally {
                jdbcClient.sql("ALTER TABLE bulk_resulting_lost RENAME TO bulk_resulting").update();
            }

            assertProblem(detail, 503, "DEPENDENCY_UNAVAILABLE");
            assertProblem(list, 503, "DEPENDENCY_UNAVAILABLE");
            assertThat(detail.body()).doesNotContain("bulk_resulting").doesNotContain(MIXED.toString());
            assertThat(list.body()).doesNotContain("bulk_resulting").doesNotContain(COURT.toString());
            assertNoCommonPlatformCall();
        }
    }

    @Nested
    @DisplayName("A NOT_TAKEN row hides nothing, counts in no banner and labels nothing (User Story 4 sc 4)")
    class NotTakenInSearch {

        /** The committed stubs list this hearing at court B99ZZ99 on 2026-12-01, unshared and undrafted. */
        private static final UUID LISTED = UUID.fromString("33333333-3333-4333-8333-000000000001");

        @Test
        void a_not_taken_row_should_leave_the_hearing_listed_uncounted_and_unlabelled() throws Exception {
            batch(MIXED, COURT, CREATED, "REFUSED", null, "enforce", 1, 1, null);
            row(MIXED, LISTED, "NOT_TAKEN", List.of(), HOLDER, null, null);

            final HttpResponse<String> response = read(USER, "/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01");

            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            final JsonNode body = json(response);
            assertThat(body.get("inFlightCount").asInt()).isZero();
            final List<JsonNode> rows = body.get("groups").valueStream()
                    .flatMap(group -> group.get("hearings").valueStream()).toList();
            assertThat(rows).filteredOn(row -> LISTED.toString().equals(row.get("hearingId").asString()))
                    .singleElement().satisfies(row -> assertThat(row.get("failedToShare").asBoolean()).isFalse());
        }
    }
}

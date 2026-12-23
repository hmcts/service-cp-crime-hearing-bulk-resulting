package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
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
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * User Story 2 (FR-014 to FR-017): hearing's draft answer stubbed per hearing over the committed
 * stubs, where hearing 11 answers a draft and every other hearing none. Eligible with no draft and
 * no batch rows: hearings 1, 2, 3, 8, 9 and 10. The candidate cache keeps its configured lifetime
 * here, so a draft saved within it must still hide its hearing. The ownership reader over
 * {@code bulk_draft_owner} is bound in this context only ({@link OwnershipReader}, phase 7a); with no
 * record seeded every draft hides its hearing, as on production's {@code NoBulkDraftVersions}.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "bulkresulting.cp.initial-backoff=1ms")
@Import({ControlledTicker.Configuration.class, OwnershipReader.class})
class SearchDraftIT {

    private static final String OU_CODE = "B99ZZ99";
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final String USER_A = "77777777-7777-4777-8777-777777777777";
    private static final String USER_B = "88888888-8888-4888-8888-888888888888";
    private static final String SEARCH_PATH = "/hearings?ouCode=" + OU_CODE + "&hearingDate=2026-12-01";
    private static final String LISTING = "/listing-query-api/query/api/rest/listing/hearings/range-search";
    private static final String ROTA_BUSINESS_TYPES =
            "/referencedata-query-api/query/api/rest/referencedata/rota-business-types";
    private static final String DRAFT_ACCEPT = "application/vnd.hearing.get-draft-result-v2+json";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final GeneratedCourt GENERATED = new GeneratedCourt("B01DD00",
            UUID.fromString("11111111-1111-4111-8111-000000000098"));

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
    private ControlledTicker ticker;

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
        // Past the bulk business types' hold, so each test reads them from its own stubs.
        ticker.advance(Duration.ofMinutes(10));
        WIREMOCK.resetToDefaultMappings();
        WIREMOCK.resetRequests();
        jdbcClient.sql("DELETE FROM bulk_resulting_hearing").update();
        jdbcClient.sql("DELETE FROM bulk_resulting").update();
        jdbcClient.sql("DELETE FROM bulk_draft_owner").update();
    }

    @Nested
    @DisplayName("Bulk business types, with the candidates cached")
    class BulkBusinessTypesWithCandidatesCached {

        // Hearing 10 is returned by listing for ENF_AUTO only.

        @Test
        void a_type_newly_unmarked_should_apply_after_the_hold_even_with_candidates_cached() throws Exception {
            final String user = UUID.randomUUID().toString();
            assertThat(ids(search(user, SEARCH_PATH))).contains(hearing(10));
            flagOnly("ENF");

            assertThat(ids(search(user, SEARCH_PATH))).contains(hearing(10));
            ticker.advance(Duration.ofMinutes(5));

            assertThat(ids(search(user, SEARCH_PATH))).doesNotContain(hearing(10)).contains(hearing(1));
            WIREMOCK.verify(2, getRequestedFor(urlPathEqualTo(LISTING)).withHeader("CJSCPPUID", equalTo(user))
                    .withQueryParam("businessType", equalTo("ENF")));
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(LISTING)).withHeader("CJSCPPUID", equalTo(user))
                    .withQueryParam("businessType", equalTo("ENF_AUTO")));
        }

        @Test
        void a_type_newly_marked_should_apply_after_the_hold_even_with_candidates_cached() throws Exception {
            final String user = UUID.randomUUID().toString();
            flagOnly("ENF");
            assertThat(ids(search(user, SEARCH_PATH))).doesNotContain(hearing(10)).contains(hearing(1));
            flagOnly("ENF", "ENF_AUTO");

            assertThat(ids(search(user, SEARCH_PATH))).doesNotContain(hearing(10));
            ticker.advance(Duration.ofMinutes(5));

            assertThat(ids(search(user, SEARCH_PATH))).contains(hearing(10), hearing(1));
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(LISTING)).withHeader("CJSCPPUID", equalTo(user))
                    .withQueryParam("businessType", equalTo("ENF_AUTO")));
        }

        private void flagOnly(final String... codes) {
            final StringBuilder body = new StringBuilder("{\"rotaBusinessTypes\":[");
            for (int i = 0; i < codes.length; i++) {
                body.append(i == 0 ? "" : ",").append("{\"typeCode\":\"").append(codes[i])
                        .append("\",\"bulkResulting\":true}");
            }
            WIREMOCK.stubFor(get(urlPathEqualTo(ROTA_BUSINESS_TYPES)).atPriority(1).willReturn(aResponse()
                    .withStatus(200).withHeader("Content-Type", "application/json").withBody(body.append("]}")
                            .toString())));
        }
    }

    @Nested
    @DisplayName("A draft hides its hearing")
    class DraftHides {

        @Test
        void search_with_a_draft_version_should_hide_the_hearing_from_every_user_the_drafting_one_included()
                throws Exception {
            draft(hearing(1), versioned(2));

            for (final String user : List.of(USER_A, USER_B)) {
                final JsonNode body = search(user, SEARCH_PATH);
                assertThat(ids(body)).doesNotContain(hearing(1), hearing(11))
                        .contains(hearing(2), hearing(3), hearing(9));
                assertThat(body.get("totalMatched").asInt()).isEqualTo(5);
            }
        }

        @Test
        void search_with_no_draft_should_list_the_hearing() throws Exception {
            draft(hearing(1), "{\"targets\":[{\"targetId\":\"99999999-9999-4999-8999-000000000001\"}]}");

            final JsonNode body = search(USER_A, SEARCH_PATH);

            assertThat(ids(body)).contains(hearing(1));
            assertThat(body.get("totalMatched").asInt()).isEqualTo(6);
            WIREMOCK.verify(getRequestedFor(urlPathEqualTo(draftPath(hearing(1))))
                    .withHeader("Accept", equalTo(DRAFT_ACCEPT)).withHeader("CJSCPPUID", equalTo(USER_A)));
        }

        @Test
        void search_after_the_draft_is_deleted_should_list_the_hearing_again() throws Exception {
            draft(hearing(1), versioned(2));
            assertThat(ids(search(USER_A, SEARCH_PATH))).doesNotContain(hearing(1));

            draft(hearing(1), "{\"targets\":[]}");

            assertThat(ids(search(USER_A, SEARCH_PATH))).contains(hearing(1));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"version\":4,\"hearingId\":\"x\",\"resultLines\":{}}",
            "{\"version\":4,\"hearingId\":\"x\",\"targets\":[{\"targetId\":\"t\"}]}"})
        void search_after_a_clerk_empties_the_draft_should_list_the_hearing_again(final String emptied)
                throws Exception {
            draft(hearing(1), versioned(3));
            assertThat(ids(search(USER_A, SEARCH_PATH))).doesNotContain(hearing(1));

            draft(hearing(1), emptied);

            assertThat(ids(search(USER_A, SEARCH_PATH))).contains(hearing(1));
        }

        @Test
        void search_after_a_draft_is_saved_within_the_candidate_cache_window_should_hide_the_hearing()
                throws Exception {
            final String user = UUID.randomUUID().toString();
            assertThat(ids(search(user, SEARCH_PATH))).contains(hearing(2));

            draft(hearing(2), versioned(1));

            assertThat(ids(search(user, SEARCH_PATH))).doesNotContain(hearing(2));
            // Listing was read once (one call per business type); the drafts on every search.
            WIREMOCK.verify(2, getRequestedFor(urlPathEqualTo(LISTING)).withHeader("CJSCPPUID", equalTo(user)));
            WIREMOCK.verify(2, getRequestedFor(urlPathEqualTo(draftPath(hearing(2)))));
        }

        @Test
        void search_with_someone_elses_draft_on_a_failed_hearing_should_hide_it_then_list_it_labelled_once_deleted()
                throws Exception {
            row(batch(USER_A), hearing(9), "TECHNICAL_FAILURE");
            draft(hearing(9), versioned(5));

            assertThat(ids(search(USER_A, SEARCH_PATH))).doesNotContain(hearing(9));

            draft(hearing(9), "{\"targets\":[]}");

            final JsonNode body = search(USER_A, SEARCH_PATH);
            assertThat(rows(body)).filteredOn(row -> hearing(9).toString().equals(row.get("hearingId").asString()))
                    .singleElement().satisfies(row -> assertThat(row.get("failedToShare").asBoolean()).isTrue());
        }

        @Test
        void search_with_drafts_should_leave_the_batch_store_unchanged() throws Exception {
            final UUID batch = batch(USER_A);
            row(batch, hearing(1), "PENDING");
            row(batch, hearing(9), "TECHNICAL_FAILURE");
            draft(hearing(9), versioned(5));
            draft(hearing(2), versioned(1));
            final List<String> before = store();

            search(USER_A, SEARCH_PATH);
            search(USER_B, SEARCH_PATH);

            assertThat(store()).hasSize(3).isEqualTo(before);
        }
    }

    @Nested
    @DisplayName("Bulk's own draft: the version the ownership record holds")
    class BulksOwnDraft {

        @Test
        void search_with_bulks_recorded_version_on_a_failed_hearing_should_list_it_labelled() throws Exception {
            final UUID batch = batch(USER_A);
            row(batch, hearing(9), "TECHNICAL_FAILURE");
            owner(hearing(9), DAY, 5, batch);
            draft(hearing(9), versioned(5));

            for (final String user : List.of(USER_A, USER_B)) {
                final JsonNode body = search(user, SEARCH_PATH);
                assertThat(label(body, hearing(9))).as(user).isTrue();
                assertThat(body.get("totalMatched").asInt()).isEqualTo(6);
            }
        }

        @Test
        void search_with_a_draft_moved_on_from_bulks_recorded_version_should_hide_the_hearing() throws Exception {
            final UUID batch = batch(USER_A);
            row(batch, hearing(9), "TECHNICAL_FAILURE");
            owner(hearing(9), DAY, 5, batch);
            draft(hearing(9), versioned(6));

            final JsonNode body = search(USER_A, SEARCH_PATH);

            assertThat(ids(body)).doesNotContain(hearing(9));
            assertThat(body.get("totalMatched").asInt()).isEqualTo(5);
        }

        @Test
        void search_with_a_draft_below_bulks_recorded_version_should_hide_the_hearing() throws Exception {
            final UUID batch = batch(USER_A);
            row(batch, hearing(9), "TECHNICAL_FAILURE");
            owner(hearing(9), DAY, 5, batch);
            draft(hearing(9), versioned(4));

            final JsonNode body = search(USER_A, SEARCH_PATH);

            assertThat(ids(body)).doesNotContain(hearing(9));
            assertThat(body.get("totalMatched").asInt()).isEqualTo(5);
        }

        @Test
        void search_with_bulks_version_recorded_for_another_day_only_should_hide_the_hearing() throws Exception {
            final UUID batch = batch(USER_A);
            row(batch, hearing(9), "TECHNICAL_FAILURE");
            owner(hearing(9), DAY.minusDays(1), 5, batch);
            draft(hearing(9), versioned(5));

            assertThat(ids(search(USER_A, SEARCH_PATH))).doesNotContain(hearing(9));
        }

        @Test
        void search_with_bulks_recorded_version_and_not_eligible_latest_should_list_it_unlabelled() throws Exception {
            final UUID batch = batch(USER_A);
            row(batch, hearing(9), "NOT_ELIGIBLE");
            owner(hearing(9), DAY, 2, batch);
            draft(hearing(9), versioned(2));

            assertThat(label(search(USER_A, SEARCH_PATH), hearing(9))).isFalse();
        }

        @Test
        void search_with_bulks_recorded_version_and_no_batch_rows_should_list_it_unlabelled() throws Exception {
            owner(hearing(2), DAY, 3, UUID.randomUUID());
            draft(hearing(2), versioned(3));

            final JsonNode body = search(USER_A, SEARCH_PATH);

            assertThat(label(body, hearing(2))).isFalse();
            assertThat(body.get("totalMatched").asInt()).isEqualTo(6);
        }

        @Test
        void search_should_leave_the_ownership_record_unchanged() throws Exception {
            final UUID batch = batch(USER_A);
            row(batch, hearing(9), "TECHNICAL_FAILURE");
            owner(hearing(9), DAY, 5, batch);
            owner(hearing(2), DAY, 1, batch);
            draft(hearing(9), versioned(5));
            draft(hearing(2), versioned(4));
            final List<String> before = owners();

            search(USER_A, SEARCH_PATH);
            search(USER_B, SEARCH_PATH);

            assertThat(owners()).hasSize(2).isEqualTo(before);
        }

        /** The hearing's label; fails when the hearing is not listed. */
        private boolean label(final JsonNode body, final UUID hearingId) {
            return rows(body).stream().filter(row -> hearingId.toString().equals(row.get("hearingId").asString()))
                    .findFirst().map(row -> row.get("failedToShare").asBoolean())
                    .orElseThrow(() -> new AssertionError("hearing " + hearingId + " is not listed"));
        }

        private List<String> owners() {
            return jdbcClient.sql("SELECT row_to_json(o)::text FROM bulk_draft_owner o ORDER BY o.hearing_id")
                    .query(String.class).list();
        }
    }

    @Nested
    @DisplayName("Paging after the drafts")
    class Paging {

        @Test
        void search_of_150_eligible_with_20_drafts_should_match_130_and_put_30_rows_on_page_two() throws Exception {
            GENERATED.stub(WIREMOCK, 150);
            IntStream.rangeClosed(1, 20).forEach(n -> draft(GeneratedCourt.hearing(n * 7), versioned(n)));

            final JsonNode page1 = search(USER_A, generatedPath(1));
            final JsonNode page2 = search(USER_A, generatedPath(2));

            assertThat(page1.get("totalMatched").asInt()).isEqualTo(130);
            assertThat(page1.get("totalPages").asInt()).isEqualTo(2);
            assertThat(rows(page1)).hasSize(100);
            assertThat(rows(page2)).hasSize(30);
            assertThat(ids(page1)).doesNotContain(GeneratedCourt.hearing(7), GeneratedCourt.hearing(140));
            assertThat(ids(page2)).doesNotContain(GeneratedCourt.hearing(7), GeneratedCourt.hearing(140));
        }
    }

    @Nested
    @DisplayName("A failed draft read fails the search")
    class FailedRead {

        @ParameterizedTest(name = "draft status {0} -> {1} {2}")
        @CsvSource({
            "401, 403, DEPENDENCY_ACCESS_DENIED",
            "403, 403, DEPENDENCY_ACCESS_DENIED",
            "408, 503, DEPENDENCY_UNAVAILABLE",
            "429, 503, DEPENDENCY_UNAVAILABLE",
            "503, 503, DEPENDENCY_UNAVAILABLE",
            "504, 503, DEPENDENCY_UNAVAILABLE",
            "500, 502, DEPENDENCY_FAILED",
            "502, 502, DEPENDENCY_FAILED"
        })
        void search_with_a_draft_read_off_the_page_failing_should_fail_by_the_mapping(final int status,
                                                                                    final int expected,
                                                                                    final String code)
                throws Exception {
            assertOffPageFailure(aResponse().withStatus(status), expected, code);
        }

        @Test
        void search_with_a_draft_read_off_the_page_reset_should_be_unavailable() throws Exception {
            assertOffPageFailure(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER), 503, "DEPENDENCY_UNAVAILABLE");
        }

        @ParameterizedTest(name = "draft body [{0}] -> 502")
        @CsvSource(value = {"''", "{}"}, emptyValue = "")
        void search_with_an_unusable_draft_answer_off_the_page_should_fail(final String body) throws Exception {
            assertOffPageFailure(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                    .withBody(body), 502, "DEPENDENCY_FAILED");
        }

        private void assertOffPageFailure(final ResponseDefinitionBuilder answer, final int expected,
                                          final String code) throws IOException, InterruptedException {
            GENERATED.stub(WIREMOCK, 150);
            // Hearing 150 is in courtroom 5, so on page 2: page 1 is still refused.
            WIREMOCK.stubFor(get(urlPathEqualTo(draftPath(GeneratedCourt.hearing(150)))).atPriority(1)
                    .willReturn(answer));

            final HttpResponse<String> response = call(USER_A, generatedPath(1));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(expected);
            assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                    type -> assertThat(type).startsWith("application/problem+json"));
            assertThat(MAPPER.readTree(response.body()).get("code").asString()).isEqualTo(code);
            // No page is assembled: no account number is read.
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/progression-query-api/.*")));
        }
    }

    private static String generatedPath(final int page) {
        return "/hearings?ouCode=B01DD00&hearingDate=2026-12-01&page=" + page;
    }

    private static String draftPath(final UUID hearingId) {
        return "/hearing-query-api/query/api/rest/hearing/hearings/" + hearingId + "/2026-12-01/draft-result";
    }

    private static String versioned(final int version) {
        return "{\"version\":" + version + ",\"hearingId\":\"x\",\"targets\":[{\"targetId\":\"t\"}],"
                + "\"resultLines\":{\"99999999-9999-4999-8999-000000000001\":{}}}";
    }

    private static void draft(final UUID hearingId, final String body) {
        WIREMOCK.stubFor(get(urlPathEqualTo(draftPath(hearingId))).atPriority(1)
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody(body)));
    }

    private HttpResponse<String> call(final String user, final String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting" + path))
                .header("CJSCPPUID", user).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode search(final String user, final String path) throws IOException, InterruptedException {
        final HttpResponse<String> response = call(user, path);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return MAPPER.readTree(response.body());
    }

    private static List<JsonNode> rows(final JsonNode body) {
        return body.get("groups").valueStream().flatMap(group -> group.get("hearings").valueStream()).toList();
    }

    private static List<UUID> ids(final JsonNode body) {
        return rows(body).stream().map(row -> UUID.fromString(row.get("hearingId").asString())).toList();
    }

    private static UUID hearing(final int number) {
        return UUID.fromString(String.format("33333333-3333-4333-8333-%012d", number));
    }

    /** Every column of every batch and batch hearing row, as JSON text. */
    private List<String> store() {
        final List<String> all = new ArrayList<>(jdbcClient.sql(
                "SELECT row_to_json(b)::text FROM bulk_resulting b ORDER BY b.bulk_id").query(String.class).list());
        all.addAll(jdbcClient.sql("""
                        SELECT row_to_json(h)::text FROM bulk_resulting_hearing h ORDER BY h.bulk_id, h.hearing_id
                        """).query(String.class).list());
        return all;
    }

    private UUID batch(final String createdBy) {
        final UUID bulkId = UUID.randomUUID();
        jdbcClient.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, status, template_validation_mode)
                        VALUES (:bulkId, :createdBy, 'hash', '11111111-1111-4111-8111-111111111111',
                                DATE '2026-12-01', DATE '2026-12-01', '[]'::jsonb, 'IN_PROGRESS', 'enforce')
                        """)
                .param("bulkId", bulkId)
                .param("createdBy", UUID.fromString(createdBy))
                .update();
        return bulkId;
    }

    private void owner(final UUID hearingId, final LocalDate day, final int version, final UUID bulkId) {
        jdbcClient.sql("""
                        INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
                        VALUES (:h, :d, :v, :b)
                        """)
                .param("h", hearingId)
                .param("d", day)
                .param("v", version)
                .param("b", bulkId)
                .update();
    }

    private void row(final UUID bulkId, final UUID hearingId, final String status) {
        jdbcClient.sql("INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status) VALUES (:b, :h, :s)")
                .param("b", bulkId)
                .param("h", hearingId)
                .param("s", status)
                .update();
    }
}

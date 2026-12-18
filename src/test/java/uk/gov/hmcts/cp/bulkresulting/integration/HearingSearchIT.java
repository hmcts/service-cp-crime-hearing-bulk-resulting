package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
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
 * The whole search through the real HTTP stack, the real authorisation filter, a real Postgres
 * (Flyway-migrated) and WireMock standing in for usersgroups, reference data, listing, hearing and
 * progression, using the same stubs as the local docker-compose stack.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // A zero candidate-cache TTL keeps each test's listing calls its own, whatever the run order.
        properties = {"bulkresulting.cp.initial-backoff=1ms", "bulkresulting.search.candidate-cache-ttl=0s"})
@Import(ControlledTicker.Configuration.class)
class HearingSearchIT {

    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final String COURT = "B99ZZ99";
    private static final String OTHER_COURT = "B01ZZ00";
    private static final String R1 = "22222222-2222-4222-8222-000000000001";
    private static final String LISTING = "/listing-query-api/query/api/rest/listing/hearings/range-search";
    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String COURTROOMS = "/referencedata-query-api/query/api/rest/referencedata/courtrooms";
    private static final String ROTA_BUSINESS_TYPES =
            "/referencedata-query-api/query/api/rest/referencedata/rota-business-types";
    private static final String ROTA_ACCEPT = "application/vnd.referencedata.query.rota-business-types+json";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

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
    }

    @AfterEach
    void clearStubs() {
        WIREMOCK.resetToDefaultMappings();
    }

    @Test
    void search_should_return_eligible_hearings_grouped_sorted_and_labelled() throws Exception {
        final UUID batch = insertBatch(USER);
        insertHearing(batch, hearing(8), "IN_PROGRESS");
        insertHearing(batch, hearing(9), "TECHNICAL_FAILURE");

        final HttpResponse<String> response = call("/hearings?ouCode=b99zz99&hearingDate=2026-12-01", USER);

        assertThat(response.statusCode()).isEqualTo(200);
        final JsonNode body = MAPPER.readTree(response.body());
        assertThat(body.get("totalMatched").asInt()).isEqualTo(5);
        assertThat(body.get("displayedCount").asInt()).isEqualTo(5);
        assertThat(body.get("totalPages").asInt()).isEqualTo(1);
        assertThat(body.get("pageSize").asInt()).isEqualTo(100);
        assertThat(body.get("inFlightCount").asInt()).isEqualTo(1);

        final JsonNode groups = body.get("groups");
        // The labelled hearing first in a group of its own, then each courtroom's rows by surname
        // (the organisation name for an organisation).
        assertThat(groups).hasSize(3);
        assertThat(groups.get(0).get("courtRoomName").asString()).isEqualTo("Courtroom 01");
        assertThat(names(groups.get(0))).containsExactly("Dan Failed");
        assertThat(groups.get(0).get("hearings").get(0).get("failedToShare").asBoolean()).isTrue();
        assertThat(groups.get(1).get("courtRoomName").asString()).isEqualTo("Courtroom 01");
        assertThat(names(groups.get(1))).containsExactly("Zara Adams", "Bob Brown");
        assertThat(groups.get(2).get("courtRoomName").asString()).isEqualTo("Courtroom 02");
        assertThat(names(groups.get(2))).containsExactly("Acme Haulage Ltd (C)", "Carl Clark");

        final JsonNode bob = groups.get(1).get("hearings").get(1);
        assertThat(bob.get("hearingType").asString()).isEqualTo("Enforcement");
        assertThat(bob.get("urn").asString()).isEqualTo("URN000002");
        assertThat(bob.get("accountNumber").asString()).isEqualTo("ACC0000002");
        assertThat(bob.get("dateOfBirth").asString()).isEqualTo("1975-06-07");
        assertThat(bob.get("offenceTitles")).hasSize(2);
        assertThat(bob.get("failedToShare").asBoolean()).isFalse();

        final JsonNode zara = groups.get(1).get("hearings").get(0);
        assertThat(zara.get("cases").get(0).get("defendants")).hasSize(2);
        assertThat(zara.get("accountNumber").asString()).isEqualTo("ACC0000001");
        assertThat(groups.get(2).get("hearings").get(0).has("accountNumber")).isFalse();

        WIREMOCK.verify(getRequestedFor(urlPathEqualTo(LISTING)).withHeader("CJSCPPUID", equalTo(USER))
                .withQueryParam("businessType", equalTo("ENF"))
                .withQueryParam("startDate", equalTo("2026-12-01"))
                .withQueryParam("endDate", equalTo("2026-12-01")));
        WIREMOCK.verify(getRequestedFor(urlPathEqualTo(LISTING)).withQueryParam("businessType", equalTo("ENF_AUTO")));
    }

    @Test
    void search_should_log_one_line_of_hidden_counts_and_001s_buckets_with_counts_only() throws Exception {
        final UUID batch = insertBatch(USER);
        insertHearing(batch, hearing(8), "IN_PROGRESS");
        // Hearing 8 is in flight and drafted: counted once, as in flight. Hearing 9 is drafted only, and
        // the committed stub of hearing 11 answers a draft.
        stubDraft(hearing(8), "{\"version\":1,\"resultLines\":{\"l\":{}},\"note\":\"DRAFT-CONTENT-MARKER\"}");
        stubDraft(hearing(9), "{\"version\":2,\"resultLines\":{\"l\":{}},\"note\":\"DRAFT-CONTENT-MARKER\"}");
        final ListAppender<ILoggingEvent> logs = new ListAppender<>();
        final Logger logger = (Logger) LoggerFactory.getLogger("uk.gov.hmcts.cp.bulkresulting");
        logs.start();
        logger.addAppender(logs);
        final List<String> lines;
        try {
            assertThat(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", USER).statusCode()).isEqualTo(200);
            lines = logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        } finally {
            logger.detachAppender(logs);
        }

        assertThat(lines).filteredOn(line -> line.startsWith("Hidden"))
                .containsExactly("Hidden: 1 in flight, 0 shared by bulk, 2 with a draft");
        assertThat(lines).contains(
                "Listing returned 10 single-day candidate hearing(s); dropped 1 multi-day hearing day(s)",
                "Excluded 1 candidate hearing(s) with no courtroom: their share state cannot be read",
                "Share state: 7 eligible, 2 shared or with an application, 0 not returned by hearing");
        assertThat(lines).noneMatch(line -> Stream.of("2026-12-01", USER, "DRAFT-CONTENT-MARKER", "synthetic draft",
                "Zara", "Adams", "Brown", "Acme", "Clark", "Failed", "Inflight", "Drafted", "URN0000", "ACC0000",
                "1980-02-03", "1975-06-07").anyMatch(line::contains));
    }

    @Test
    void search_should_page_rows_and_repeat_group_headers() throws Exception {
        final HttpResponse<String> response = call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&page=2", USER);

        assertThat(response.statusCode()).isEqualTo(200);
        final JsonNode body = MAPPER.readTree(response.body());
        assertThat(body.get("page").asInt()).isEqualTo(2);
        assertThat(body.get("displayedCount").asInt()).isZero();
        assertThat(body.get("groups")).isEmpty();
    }

    @Test
    void search_should_call_listing_once_for_one_business_type_and_pass_the_session() throws Exception {
        final HttpResponse<String> response =
                call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&businessType=ENF_AUTO&session=AM&courtRoomId=" + R1,
                        USER);

        assertThat(response.statusCode()).isEqualTo(200);
        WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(LISTING)));
        WIREMOCK.verify(getRequestedFor(urlPathEqualTo(LISTING)).withQueryParam("courtSession", equalTo("AM"))
                .withQueryParam("courtRoomId", equalTo(R1)));
    }

    @Test
    void search_should_send_listing_no_session_when_the_session_is_any_or_omitted() throws Exception {
        assertThat(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&businessType=ENF&session=ANY", USER)
                .statusCode()).isEqualTo(200);
        assertThat(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&businessType=ENF", USER).statusCode())
                .isEqualTo(200);

        WIREMOCK.verify(2, getRequestedFor(urlPathEqualTo(LISTING)));
        WIREMOCK.verify(2, getRequestedFor(urlPathEqualTo(LISTING)).withQueryParam("courtSession", absent()));
    }

    @Nested
    @DisplayName("Hearing date: any date, past or future, with no range check")
    class AnyHearingDate {

        private final LocalDate today = LocalDate.now(ZoneId.of("Europe/London"));

        @Test
        void search_for_today_should_be_searched_with_the_date_as_both_ends_of_the_range() throws Exception {
            assertSearched(today.toString());
        }

        @Test
        void search_for_tomorrow_should_be_searched_with_the_date_as_both_ends_of_the_range() throws Exception {
            assertSearched(today.plusDays(1).toString());
        }

        @Test
        void search_for_a_date_a_year_ahead_should_be_searched_with_the_date_as_both_ends_of_the_range()
                throws Exception {
            assertSearched(today.plusDays(365).toString());
        }

        @Test
        void search_for_a_date_a_year_ago_should_be_searched_with_the_date_as_both_ends_of_the_range()
                throws Exception {
            assertSearched(today.minusDays(365).toString());
        }

        @Test
        void search_for_tomorrow_with_a_non_bulk_type_and_a_foreign_courtroom_should_refuse_the_business_type()
                throws Exception {
            assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=" + today.plusDays(1)
                    + "&businessType=REM&courtRoomId=" + UUID.randomUUID(), USER), 400, "BUSINESS_TYPE_NOT_ALLOWED");
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/listing-query-api/.*")));
        }

        @Test
        void search_for_any_hearing_date_should_never_answer_hearing_date_out_of_range() throws Exception {
            for (final String date : List.of("0001-01-01", today.minusDays(365).toString(),
                    today.minusDays(1).toString(), today.toString(), today.plusDays(1).toString(),
                    today.plusDays(28).toString(), today.plusDays(29).toString(), today.plusDays(365).toString(),
                    "9999-12-31")) {
                assertSearched(date);
            }
        }

        @Test
        void search_for_a_malformed_date_should_be_an_invalid_filter_before_any_cp_context_call() throws Exception {
            // A malformed date answers the parameters, never the retired code, and no CP context API is called.
            assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-13-01", USER), 400, "INVALID_FILTER");
            for (final String api : List.of("referencedata", "listing", "hearing", "progression")) {
                WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/" + api + "-query-api/.*")));
            }
        }

        @Test
        void search_for_a_malformed_date_with_a_non_bulk_type_and_a_foreign_courtroom_should_be_an_invalid_filter()
                throws Exception {
            // FR-006: the parameter check comes before the business type and courtroom checks.
            assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-13-01&businessType=REM&courtRoomId="
                    + UUID.randomUUID(), USER), 400, "INVALID_FILTER");
            for (final String api : List.of("referencedata", "listing", "hearing", "progression")) {
                WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/" + api + "-query-api/.*")));
            }
        }

        private void assertSearched(final String date) throws Exception {
            final HttpResponse<String> response = call("/hearings?ouCode=B99ZZ99&hearingDate=" + date, USER);

            assertThat(response.statusCode()).as("hearingDate %s", date).isEqualTo(200);
            assertThat(response.body()).doesNotContain("HEARING_DATE_OUT_OF_RANGE");
            WIREMOCK.verify(getRequestedFor(urlPathEqualTo(LISTING)).withQueryParam("startDate", equalTo(date))
                    .withQueryParam("endDate", equalTo(date)));
        }
    }

    @Nested
    @DisplayName("Bulk business types from reference data's bulkResulting flag")
    class BulkBusinessTypesFromReferenceData {

        @Test
        void search_with_no_business_type_should_search_every_flagged_type_once_and_merge_them() throws Exception {
            final JsonNode body = MAPPER.readTree(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", USER).body());

            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(ROTA_BUSINESS_TYPES))
                    .withQueryParam("bulkResulting", equalTo("true"))
                    .withQueryParam("jurisdiction", absent())
                    .withQueryParam("typeCode", absent())
                    .withHeader("Accept", equalTo(ROTA_ACCEPT))
                    .withHeader("CJSCPPUID", equalTo(USER)));
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(LISTING)).withQueryParam("businessType", equalTo("ENF")));
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(LISTING))
                    .withQueryParam("businessType", equalTo("ENF_AUTO")));
            // Hearing 2 is returned under both types and listed once.
            assertThat(rowsOf(body)).filteredOn(row -> hearing(2).toString().equals(row.get("hearingId").asString()))
                    .hasSize(1);
        }

        @Test
        void search_for_enf_should_search_enf_only() throws Exception {
            assertThat(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&businessType=ENF", USER).statusCode())
                    .isEqualTo(200);

            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(ROTA_BUSINESS_TYPES)));
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(LISTING)));
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(LISTING)).withQueryParam("businessType", equalTo("ENF")));
        }

        @Test
        void search_for_a_type_reference_data_does_not_flag_should_be_refused_with_no_listing_request()
                throws Exception {
            assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&businessType=REM", USER), 400,
                    "BUSINESS_TYPE_NOT_ALLOWED");

            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(ROTA_BUSINESS_TYPES)));
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/listing-query-api/.*")));
        }

        @Test
        void a_type_newly_unmarked_should_apply_once_the_5_minute_hold_has_passed() throws Exception {
            assertThat(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", USER).statusCode()).isEqualTo(200);
            stubRotaBusinessTypes(rota("ENF"));

            ticker.advance(Duration.ofMinutes(5).minusSeconds(1));
            assertThat(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&businessType=ENF_AUTO", USER)
                    .statusCode()).isEqualTo(200);

            ticker.advance(Duration.ofSeconds(1));
            final JsonNode body = MAPPER.readTree(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", USER).body());
            assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&businessType=ENF_AUTO", USER), 400,
                    "BUSINESS_TYPE_NOT_ALLOWED");

            WIREMOCK.verify(2, getRequestedFor(urlPathEqualTo(ROTA_BUSINESS_TYPES)));
            WIREMOCK.verify(2, getRequestedFor(urlPathEqualTo(LISTING))
                    .withQueryParam("businessType", equalTo("ENF_AUTO")));
            assertThat(rowsOf(body)).isNotEmpty().allSatisfy(row ->
                    assertThat(row.get("businessType").asString()).isEqualTo("ENF"));
        }

        @Test
        void a_type_newly_marked_should_apply_once_the_5_minute_hold_has_passed() throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(LISTING)).withQueryParam("businessType", equalTo("REM")).atPriority(1)
                    .willReturn(okJson("{\"results\":0,\"pageCount\":1,\"hearings\":[]}")));
            assertThat(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", USER).statusCode()).isEqualTo(200);
            stubRotaBusinessTypes(rota("ENF", "ENF_AUTO", "REM"));

            assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&businessType=REM", USER), 400,
                    "BUSINESS_TYPE_NOT_ALLOWED");
            ticker.advance(Duration.ofMinutes(5));

            assertThat(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&businessType=REM", USER).statusCode())
                    .isEqualTo(200);
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(LISTING)).withQueryParam("businessType", equalTo("REM")));
        }

        @ParameterizedTest
        @ValueSource(ints = {401, 403})
        void reference_data_refusing_the_user_should_be_403_with_no_listing_request(final int status)
                throws Exception {
            stubRotaBusinessTypesStatus(status);

            assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", USER), 403,
                    "DEPENDENCY_ACCESS_DENIED");
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/listing-query-api/.*")));
        }

        @ParameterizedTest
        @ValueSource(ints = {408, 429, 503, 504})
        void reference_data_giving_no_answer_should_be_503_with_no_listing_request(final int status)
                throws Exception {
            stubRotaBusinessTypesStatus(status);

            assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", USER), 503,
                    "DEPENDENCY_UNAVAILABLE");
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/listing-query-api/.*")));
        }

        @Test
        void reference_data_resetting_the_connection_should_be_503_with_no_listing_request() throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(ROTA_BUSINESS_TYPES)).atPriority(1)
                    .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", USER), 503,
                    "DEPENDENCY_UNAVAILABLE");
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/listing-query-api/.*")));
        }

        @Test
        void reference_data_failing_should_be_502_with_no_listing_request() throws Exception {
            stubRotaBusinessTypesStatus(500);

            assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", USER), 502, "DEPENDENCY_FAILED");
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/listing-query-api/.*")));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"rotaBusinessTypes\":[]}",
            "{\"rotaBusinessTypes\":[{\"typeCode\":\"ENF\",\"bulkResulting\":false},{\"typeCode\":\"REM\"}]}"})
        void reference_data_flagging_no_bulk_type_should_be_502_with_no_listing_request(final String body)
                throws Exception {
            stubRotaBusinessTypes(body);

            assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", USER), 502, "DEPENDENCY_FAILED");
            assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&businessType=ENF", USER), 502,
                    "DEPENDENCY_FAILED");
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/listing-query-api/.*")));
        }

        private static String rota(final String... flagged) {
            return Stream.of(flagged).map(code -> "{\"typeCode\":\"" + code + "\",\"bulkResulting\":true}")
                    .collect(Collectors.joining(",", "{\"rotaBusinessTypes\":[", "]}"));
        }

        private static void stubRotaBusinessTypes(final String body) {
            WIREMOCK.stubFor(get(urlPathEqualTo(ROTA_BUSINESS_TYPES)).atPriority(1).willReturn(aResponse()
                    .withStatus(200).withHeader("Content-Type", "application/json").withBody(body)));
        }

        private static void stubRotaBusinessTypesStatus(final int status) {
            WIREMOCK.stubFor(get(urlPathEqualTo(ROTA_BUSINESS_TYPES)).atPriority(1)
                    .willReturn(aResponse().withStatus(status)));
        }

        private static List<JsonNode> rowsOf(final JsonNode body) {
            return body.get("groups").valueStream().flatMap(group -> group.get("hearings").valueStream()).toList();
        }
    }

    @Test
    void search_for_a_past_date_should_list_a_hearing_that_failed_on_that_date_labelled_with_no_placement_read()
            throws Exception {
        // The fixtures are for 2026-12-01, a past date; AnyHearingDate covers today minus 1 itself.
        final UUID batch = insertBatch(USER);
        insertHearing(batch, hearing(9), "TECHNICAL_FAILURE");

        final HttpResponse<String> response = call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", USER);

        assertThat(response.statusCode()).isEqualTo(200);
        final List<JsonNode> rows = MAPPER.readTree(response.body()).get("groups").valueStream()
                .flatMap(group -> group.get("hearings").valueStream()).toList();
        assertThat(rows).filteredOn(row -> hearing(9).toString().equals(row.get("hearingId").asString()))
                .singleElement().satisfies(row -> assertThat(row.get("failedToShare").asBoolean()).isTrue());
        // User Story 1 scenario 3: the user's court placements are never read.
        WIREMOCK.verify(0, getRequestedFor(urlPathMatching(
                "/usersgroups-query-api/(?!query/api/rest/usersgroups/users/logged-in-user/permissions$).*")));
    }

    @Test
    void search_for_a_page_past_the_end_should_be_empty_with_the_totals_of_page_one() throws Exception {
        final JsonNode first = MAPPER.readTree(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", USER).body());

        for (final String page : List.of("2", "2147483647")) {
            final HttpResponse<String> response =
                    call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&page=" + page, USER);

            assertThat(response.statusCode()).as("page %s", page).isEqualTo(200);
            final JsonNode body = MAPPER.readTree(response.body());
            assertThat(body.get("groups")).isEmpty();
            assertThat(body.get("displayedCount").asInt()).isZero();
            assertThat(body.get("totalMatched").asInt()).isEqualTo(first.get("totalMatched").asInt());
            assertThat(body.get("totalPages").asInt()).isEqualTo(first.get("totalPages").asInt());
        }
    }

    @Test
    void search_for_an_ou_code_reference_data_does_not_know_should_be_502_with_no_placement_read() throws Exception {
        WIREMOCK.stubFor(get(urlPathEqualTo(COURTROOMS)).withQueryParam("oucode", equalTo("B01YY00"))
                .willReturn(okJson("{\"organisationunits\":[]}")));

        assertProblem(call("/hearings?ouCode=B01YY00&hearingDate=2026-12-01", USER), 502, "DEPENDENCY_FAILED");
        WIREMOCK.verify(0, getRequestedFor(urlPathMatching(
                "/usersgroups-query-api/(?!query/api/rest/usersgroups/users/logged-in-user/permissions$).*")));
        WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/listing-query-api/.*")));
    }

    @Test
    void search_should_refuse_a_missing_or_invalid_filter() throws Exception {
        assertProblem(call("/hearings?ouCode=B99ZZ99", USER), 400, "INVALID_FILTER");
        for (final String api : List.of("referencedata", "listing", "hearing", "progression")) {
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/" + api + "-query-api/.*")));
        }
        assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=not-a-date", USER), 400, "INVALID_FILTER");
        assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&businessType=", USER), 400,
                "INVALID_FILTER");
        WIREMOCK.verify(0, getRequestedFor(urlPathEqualTo(LISTING)));
        WIREMOCK.verify(0, getRequestedFor(urlPathEqualTo(ROTA_BUSINESS_TYPES)));
        assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&courtRoomId="
                + UUID.randomUUID(), USER), 400, "INVALID_FILTER");
    }

    @Test
    void search_with_a_user_id_that_is_not_a_uuid_and_an_invalid_page_should_be_401() throws Exception {
        final HttpResponse<String> response = call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&page=0",
                "not-a-uuid");

        assertProblem(response, 401, "UNAUTHENTICATED");
        WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/referencedata-query-api/.*")));
    }

    @Test
    void search_without_a_user_and_with_a_malformed_date_should_be_401() throws Exception {
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                URI.create(base() + "/hearings?ouCode=B99ZZ99&hearingDate=not-a-date")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void search_with_an_invalid_page_or_an_empty_business_type_should_be_an_invalid_filter() throws Exception {
        assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&page=0", USER), 400, "INVALID_FILTER");
        assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-03&page=0", USER), 400, "INVALID_FILTER");
        assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&businessType=", USER), 400,
                "INVALID_FILTER");
        assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-03&businessType=", USER), 400,
                "INVALID_FILTER");
        WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/listing-query-api/.*")));
    }

    @Test
    void search_with_a_business_type_that_is_not_bulk_should_be_refused_before_listing() throws Exception {
        assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&businessType=REM", USER), 400,
                "BUSINESS_TYPE_NOT_ALLOWED");
        assertProblem(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01&businessType=REM&courtRoomId="
                + UUID.randomUUID(), USER), 400, "BUSINESS_TYPE_NOT_ALLOWED");
        WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/listing-query-api/.*")));
    }

    @Test
    void search_should_carry_the_business_type_on_every_row() throws Exception {
        final JsonNode body = MAPPER.readTree(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", USER).body());

        final List<JsonNode> rows = body.get("groups").valueStream()
                .flatMap(group -> group.get("hearings").valueStream()).toList();
        assertThat(rows).isNotEmpty().allSatisfy(row -> assertThat(row.hasNonNull("businessType")).isTrue());
        assertThat(rows).filteredOn(row -> hearing(10).toString().equals(row.get("hearingId").asString()))
                .singleElement().satisfies(row -> assertThat(row.get("businessType").asString()).isEqualTo("ENF_AUTO"));
        // Hearing 2 is returned under both types and carries the first in code order.
        assertThat(rows).filteredOn(row -> hearing(2).toString().equals(row.get("hearingId").asString()))
                .singleElement().satisfies(row -> assertThat(row.get("businessType").asString()).isEqualTo("ENF"));
    }

    @Test
    void search_should_refuse_a_request_without_a_user() throws Exception {
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                URI.create(base() + "/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void a_caller_with_the_bulk_permission_should_pass_authorisation_and_the_permissions_lookup_should_be_made_as_them()
            throws Exception {
        final String caller = UUID.randomUUID().toString();

        assertThat(call("/config", caller).statusCode()).isEqualTo(200);
        assertThat(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", caller).statusCode()).isEqualTo(200);
        WIREMOCK.verify(getRequestedFor(urlPathEqualTo(PERMISSIONS)).withHeader("CJSCPPUID", equalTo(caller)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "[]",
        "[{\"permissionId\":\"cccccccc-cccc-4ccc-8ccc-cccccccccccc\",\"object\":\"BCM\",\"action\":\"View\"}]",
        "[{\"permissionId\":\"dddddddd-dddd-4ddd-8ddd-dddddddddddd\","
            + "\"object\":\"Bulk resulting for Enforcement\",\"action\":\"Edit\"}]"})
    void a_caller_without_the_bulk_permission_should_be_refused_before_any_cp_call(final String permissions)
            throws Exception {
        final String caller = UUID.randomUUID().toString();
        WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).atPriority(1)
                .withHeader("CJSCPPUID", equalTo(caller))
                .willReturn(okJson("{\"groups\":[{\"groupId\":\"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa\","
                        + "\"groupName\":\"Legal Advisers\"}],\"switchableRoles\":[],\"permissions\":"
                        + permissions + "}")));

        assertThat(call("/config", caller).statusCode()).isEqualTo(403);
        assertThat(call("/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01", caller).statusCode()).isEqualTo(403);
        WIREMOCK.verify(0, getRequestedFor(urlPathMatching(
                "/(?!usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions$).*")));
    }

    @Test
    void another_method_on_the_search_path_should_be_refused_by_authorisation_even_with_the_search_action()
            throws Exception {
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                URI.create(base() + "/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01"))
                .header("CJSCPPUID", USER)
                .header("CPP-ACTION", "bulkresulting.search-hearings")
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(403);
        WIREMOCK.verify(0, getRequestedFor(urlPathEqualTo(LISTING)));
    }

    @Test
    void a_callers_action_on_another_unmapped_request_should_be_refused_by_authorisation() throws Exception {
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(base() + "/config"))
                .header("CJSCPPUID", USER)
                .header("CPP-ACTION", "bulkresulting.get-config")
                .PUT(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(403);
    }

    @Test
    void head_on_the_search_should_be_admitted_as_the_search() throws Exception {
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                URI.create(base() + "/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01"))
                .header("CJSCPPUID", USER)
                .HEAD().build(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void a_vendor_media_type_should_be_refused_before_authorisation() throws Exception {
        final HttpResponse<String> contentType = http.send(HttpRequest.newBuilder(
                URI.create(base() + "/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01"))
                .header("CJSCPPUID", USER)
                .header("Content-Type", "application/vnd.bulkresulting.search-hearings+json")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        final HttpResponse<String> accept = http.send(HttpRequest.newBuilder(URI.create(base() + "/config"))
                .header("CJSCPPUID", USER)
                .header("Accept", "application/json, application/vnd.bulkresulting.get-config+json")
                .GET().build(), HttpResponse.BodyHandlers.ofString());

        assertThat(contentType.statusCode()).isEqualTo(415);
        assertThat(accept.statusCode()).isEqualTo(406);
        WIREMOCK.verify(0, getRequestedFor(urlPathEqualTo(
                "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions")));
        WIREMOCK.verify(0, getRequestedFor(urlPathEqualTo(LISTING)));
    }

    @Test
    void config_should_refuse_a_request_without_a_user() throws Exception {
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(base() + "/config"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void search_should_refuse_too_many_results() throws Exception {
        stubOtherCourt();
        WIREMOCK.stubFor(get(urlPathEqualTo(LISTING)).withQueryParam("ouCode", equalTo(OTHER_COURT))
                .willReturn(okJson("{\"results\":4000,\"pageCount\":1,\"hearings\":[]}")));

        assertProblem(call("/hearings?ouCode=B01ZZ00&hearingDate=2026-12-01", USER), 422, "TOO_MANY_RESULTS");
    }

    @Test
    void search_should_refuse_a_total_at_the_cap_for_one_business_type_before_any_hearing_call() throws Exception {
        stubOtherCourt();
        WIREMOCK.stubFor(get(urlPathEqualTo(LISTING)).withQueryParam("ouCode", equalTo(OTHER_COURT))
                .withQueryParam("businessType", equalTo("ENF"))
                .willReturn(okJson("{\"results\":0,\"pageCount\":1,\"hearings\":[]}")));
        WIREMOCK.stubFor(get(urlPathEqualTo(LISTING)).withQueryParam("ouCode", equalTo(OTHER_COURT))
                .withQueryParam("businessType", equalTo("ENF_AUTO"))
                .willReturn(okJson("{\"results\":4000,\"pageCount\":1,\"hearings\":[]}")));

        assertProblem(call("/hearings?ouCode=B01ZZ00&hearingDate=2026-12-01", USER), 422, "TOO_MANY_RESULTS");
        WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/hearing-query-api/.*")));
    }

    @Test
    void search_should_refuse_a_listing_answer_of_more_than_one_page_as_too_many_results() throws Exception {
        stubOtherCourt();
        WIREMOCK.stubFor(get(urlPathEqualTo(LISTING)).withQueryParam("ouCode", equalTo(OTHER_COURT))
                .willReturn(okJson("{\"results\":10,\"pageCount\":2,\"hearings\":[]}")));

        assertProblem(call("/hearings?ouCode=B01ZZ00&hearingDate=2026-12-01", USER), 422, "TOO_MANY_RESULTS");
        WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/hearing-query-api/.*")));
    }

    @Test
    void search_should_answer_502_when_listing_gives_no_usable_total() throws Exception {
        stubOtherCourt();
        for (final String body : List.of("", "{\"hearings\":[]}", "{\"results\":\"7\",\"hearings\":[]}",
                "{\"results\":1,\"pageCount\":\"x\",\"hearings\":[]}")) {
            WIREMOCK.stubFor(get(urlPathEqualTo(LISTING)).withQueryParam("ouCode", equalTo(OTHER_COURT))
                    .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                            .withBody(body)));

            final HttpResponse<String> response = call("/hearings?ouCode=B01ZZ00&hearingDate=2026-12-01", USER);

            assertThat(response.statusCode()).as("listing body [%s]", body).isEqualTo(502);
            assertProblem(response, 502, "DEPENDENCY_FAILED");
        }
    }

    @Test
    void search_should_answer_503_when_listing_is_unavailable_and_502_when_it_fails() throws Exception {
        stubOtherCourt();
        WIREMOCK.stubFor(get(urlPathEqualTo(LISTING)).withQueryParam("ouCode", equalTo(OTHER_COURT))
                .willReturn(aResponse().withStatus(503)));
        assertProblem(call("/hearings?ouCode=B01ZZ00&hearingDate=2026-12-01", USER), 503, "DEPENDENCY_UNAVAILABLE");
        WIREMOCK.verify(3, getRequestedFor(urlPathEqualTo(LISTING)));

        WIREMOCK.stubFor(get(urlPathEqualTo(LISTING)).withQueryParam("ouCode", equalTo(OTHER_COURT))
                .willReturn(aResponse().withStatus(400)));
        assertProblem(call("/hearings?ouCode=B01ZZ00&hearingDate=2026-12-02", USER), 502, "DEPENDENCY_FAILED");
    }

    @Test
    void config_should_return_the_settings() throws Exception {
        final HttpResponse<String> response = call("/config", USER);

        assertThat(response.statusCode()).isEqualTo(200);
        final JsonNode body = MAPPER.readTree(response.body());
        assertThat(body.get("maxBatchSize").asInt()).isEqualTo(100);
        assertThat(body.has("searchWindowDays")).isFalse();
    }

    @Test
    void health_should_be_up_without_a_user() throws Exception {
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                URI.create(base() + "/actuator/health/readiness")).GET().build(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("UP");
    }

    private static void stubDraft(final UUID hearingId, final String body) {
        WIREMOCK.stubFor(get(urlPathEqualTo("/hearing-query-api/query/api/rest/hearing/hearings/" + hearingId
                + "/2026-12-01/draft-result")).atPriority(1).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    private void stubOtherCourt() {
        WIREMOCK.stubFor(get(urlPathEqualTo(COURTROOMS)).withQueryParam("oucode", equalTo(OTHER_COURT))
                .willReturn(okJson("{\"organisationunits\":[{\"id\":\"" + UUID.randomUUID()
                        + "\",\"oucode\":\"B01ZZ00\",\"courtrooms\":[]}]}")));
    }

    private static List<String> names(final JsonNode group) {
        return group.get("hearings").valueStream().map(row -> row.get("defendantName").asString()).toList();
    }

    private static void assertProblem(final HttpResponse<String> response, final int status, final String code)
            throws IOException {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/problem+json"));
        assertThat(MAPPER.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    private HttpResponse<String> call(final String path, final String user) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create(base() + path)).header("CJSCPPUID", user).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private String base() {
        return baseUrl(port) + "/bulkresulting";
    }

    private static UUID hearing(final int number) {
        return UUID.fromString(String.format("33333333-3333-4333-8333-%012d", number));
    }

    private UUID insertBatch(final String createdBy) {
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

    private void insertHearing(final UUID bulkId, final UUID hearingId, final String status) {
        jdbcClient.sql("INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status) VALUES (:b, :h, :s)")
                .param("b", bulkId)
                .param("h", hearingId)
                .param("s", status)
                .update();
    }
}

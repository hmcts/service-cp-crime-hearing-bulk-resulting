package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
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
 * User Story 4, the label and User Story 3's order (FR-012, FR-013, FR-018 to FR-022): batch rows
 * seeded in a real Postgres (V1's columns and statuses only) against the committed WireMock stubs,
 * whose hearing answer
 * reports every stubbed hearing day unshared unless the stub says otherwise. Eligible with no batch
 * rows: hearings 1, 2, 3, 8, 9 and 10; hearing 6 is shared, hearing 7 has an application and
 * hearing 11 has a draft. The ownership reader over {@code bulk_draft_owner} is bound in this
 * context only ({@link OwnershipReader}, phase 7a).
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"bulkresulting.cp.initial-backoff=1ms", "bulkresulting.search.candidate-cache-ttl=0s"})
@Import(OwnershipReader.class)
class SearchLabelIT {

    private static final String USER_A = "77777777-7777-4777-8777-777777777777";
    private static final String USER_B = "88888888-8888-4888-8888-888888888888";
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final String SEARCH_PATH = "/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01";
    private static final OffsetDateTime EARLIER = OffsetDateTime.of(2026, 12, 1, 9, 0, 0, 0, ZoneOffset.UTC);
    private static final OffsetDateTime LATER = EARLIER.plusHours(2);
    /*
     * PostgreSQL orders uuid by unsigned bytes, so HIGH_ID is the higher id there; Java's signed
     * UUID.compareTo puts it lower. Ordering done in Java would pick the other batch.
     */
    private static final UUID LOW_ID = UUID.fromString("7fffffff-ffff-4fff-bfff-ffffffffffff");
    private static final UUID HIGH_ID = UUID.fromString("80000000-0000-4000-8000-000000000000");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String COURTROOMS = "/referencedata-query-api/query/api/rest/referencedata/courtrooms";
    private static final String LISTING = "/listing-query-api/query/api/rest/listing/hearings/range-search";
    private static final String HEARINGS = "/hearing-query-api/query/api/rest/hearing/hearings";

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
        jdbcClient.sql("DELETE FROM bulk_draft_owner").update();
    }

    @Nested
    @DisplayName("In flight")
    class InFlight {

        @Test
        void search_should_hide_a_users_in_flight_hearings_from_both_users_and_count_them_for_the_submitter_only()
                throws Exception {
            final UUID batch = batch(UUID.randomUUID(), USER_A, EARLIER, DAY);
            row(batch, hearing(1), "PENDING");
            row(batch, hearing(2), "IN_PROGRESS");
            row(batch, hearing(3), "UNCONFIRMED");

            final JsonNode asA = search(USER_A);
            final JsonNode asB = search(USER_B);

            for (final JsonNode body : List.of(asA, asB)) {
                assertThat(ids(body)).doesNotContain(hearing(1), hearing(2), hearing(3))
                        .contains(hearing(8), hearing(9), hearing(10));
                assertThat(body.get("totalMatched").asInt()).isEqualTo(3);
            }
            assertThat(asA.get("inFlightCount").asInt()).isEqualTo(3);
            assertThat(asB.get("inFlightCount").asInt()).isZero();
        }

        @Test
        void search_should_count_the_callers_in_flight_hearings_across_all_their_batches() throws Exception {
            row(batch(UUID.randomUUID(), USER_A, EARLIER, DAY), hearing(1), "PENDING");
            row(batch(UUID.randomUUID(), USER_A, EARLIER.plusMinutes(1), DAY), hearing(2), "IN_PROGRESS");
            row(batch(UUID.randomUUID(), USER_A, EARLIER.plusMinutes(2), DAY.minusDays(1)), hearing(3),
                    "UNCONFIRMED");

            assertThat(search(USER_A).get("inFlightCount").asInt()).isEqualTo(3);
        }

        @Test
        void search_should_hide_a_hearing_not_taken_in_one_batch_while_in_flight_in_another() throws Exception {
            row(batch(UUID.randomUUID(), USER_A, EARLIER, DAY), hearing(1), "PENDING");
            row(batch(UUID.randomUUID(), USER_B, LATER, DAY), hearing(1), "NOT_TAKEN");

            assertThat(ids(search(USER_B))).doesNotContain(hearing(1));
        }
    }

    @Nested
    @DisplayName("Shared by bulk")
    class SharedByBulk {

        @Test
        void search_should_hide_hearings_bulk_shared_for_the_day_while_hearing_still_reports_them_unshared()
                throws Exception {
            final UUID batch = batch(UUID.randomUUID(), USER_A, EARLIER, DAY);
            row(batch, hearing(1), "SUCCESS");
            row(batch, hearing(2), "SHARED_ELSEWHERE");
            row(batch, hearing(9), "TECHNICAL_FAILURE");

            for (final String user : List.of(USER_A, USER_B)) {
                final JsonNode body = search(user);
                assertThat(ids(body)).doesNotContain(hearing(1), hearing(2));
                assertThat(body.get("totalMatched").asInt()).isEqualTo(4);
                assertThat(label(body, hearing(9))).contains(true);
            }
        }

        @Test
        void search_should_not_hide_a_hearing_shared_by_bulk_for_another_hearing_date() throws Exception {
            row(batch(UUID.randomUUID(), USER_A, EARLIER, DAY.minusDays(7)), hearing(1), "SUCCESS");

            assertThat(label(search(USER_A), hearing(1))).contains(false);
        }

        @Test
        void search_should_hide_a_late_success_on_an_older_batch_under_a_newer_failed_or_not_taken_row()
                throws Exception {
            final UUID older = batch(UUID.randomUUID(), USER_A, EARLIER, DAY);
            final UUID newer = batch(UUID.randomUUID(), USER_A, LATER, DAY);
            row(older, hearing(1), "SUCCESS");
            row(newer, hearing(1), "TECHNICAL_FAILURE");
            row(older, hearing(2), "SHARED_ELSEWHERE");
            row(newer, hearing(2), "NOT_TAKEN");

            assertThat(ids(search(USER_A))).doesNotContain(hearing(1), hearing(2));
        }
    }

    @Nested
    @DisplayName("The label: the latest attempt by batch creation, then bulk id")
    class Label {

        @Test
        void search_should_keep_the_label_when_a_later_batch_only_did_not_take_the_hearing() throws Exception {
            row(batch(UUID.randomUUID(), USER_A, EARLIER, DAY), hearing(1), "TECHNICAL_FAILURE");
            row(batch(UUID.randomUUID(), USER_B, LATER, DAY), hearing(1), "NOT_TAKEN");

            assertThat(label(search(USER_B), hearing(1))).contains(true);
        }

        @Test
        void search_should_label_a_hearing_whose_latest_attempt_failed_validation() throws Exception {
            row(batch(UUID.randomUUID(), USER_A, EARLIER, DAY), hearing(1), "NOT_SHARED");
            row(batch(UUID.randomUUID(), USER_A, LATER, DAY), hearing(1), "VALIDATION_FAILED");

            assertThat(label(search(USER_B), hearing(1))).contains(true);
        }

        @Test
        void search_should_label_a_hearing_that_failed_validation_on_bulks_own_draft() throws Exception {
            final UUID batch = batch(UUID.randomUUID(), USER_A, EARLIER, DAY);
            row(batch, hearing(1), "VALIDATION_FAILED");
            owner(hearing(1), 2, batch);
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARINGS + "/" + hearing(1) + "/2026-12-01/draft-result"))
                    .atPriority(1).willReturn(okJson("{\"version\":2,\"hearingId\":\"x\","
                            + "\"targets\":[{\"targetId\":\"t\"}],"
                            + "\"resultLines\":{\"99999999-9999-4999-8999-000000000001\":{}}}")));

            assertThat(label(search(USER_B), hearing(1))).contains(true);
        }

        @Test
        void search_should_drop_the_label_when_a_later_batch_found_the_hearing_not_eligible() throws Exception {
            row(batch(UUID.randomUUID(), USER_A, EARLIER, DAY), hearing(1), "TECHNICAL_FAILURE");
            row(batch(UUID.randomUUID(), USER_A, LATER, DAY), hearing(1), "NOT_ELIGIBLE");

            assertThat(label(search(USER_A), hearing(1))).contains(false);
        }

        @Test
        void search_should_not_let_an_older_batchs_row_updated_last_decide_the_label() throws Exception {
            final UUID older = batch(UUID.randomUUID(), USER_A, EARLIER, DAY);
            final UUID newer = batch(UUID.randomUUID(), USER_A, LATER, DAY);
            row(older, hearing(1), "TECHNICAL_FAILURE", LATER.plusHours(1));
            row(newer, hearing(1), "NOT_ELIGIBLE", LATER);
            row(older, hearing(2), "NOT_ELIGIBLE", LATER.plusHours(1));
            row(newer, hearing(2), "CONFLICT", LATER);

            final JsonNode body = search(USER_A);

            assertThat(label(body, hearing(1))).contains(false);
            assertThat(label(body, hearing(2))).contains(true);
        }

        @Test
        void search_should_let_the_higher_bulk_id_decide_between_batches_created_at_the_same_time()
                throws Exception {
            assertThat(LOW_ID.compareTo(HIGH_ID)).as("Java's signed order puts the higher id first").isPositive();
            final UUID low = batch(LOW_ID, USER_A, EARLIER, DAY);
            final UUID high = batch(HIGH_ID, USER_A, EARLIER, DAY);
            // The row updated last is in the lower batch each time, so neither update order nor Java's
            // order agrees with the answer.
            row(high, hearing(1), "TECHNICAL_FAILURE", EARLIER);
            row(low, hearing(1), "NOT_ELIGIBLE", LATER);
            row(high, hearing(2), "NOT_ELIGIBLE", EARLIER);
            row(low, hearing(2), "CONFLICT", LATER);

            final JsonNode body = search(USER_A);

            assertThat(label(body, hearing(1))).contains(true);
            assertThat(label(body, hearing(2))).contains(false);
        }

        @Test
        void search_should_drop_a_labelled_hearing_that_hearing_reports_shared_or_with_an_application()
                throws Exception {
            final UUID batch = batch(UUID.randomUUID(), USER_A, EARLIER, DAY);
            row(batch, hearing(6), "TECHNICAL_FAILURE");
            row(batch, hearing(7), "NOT_SHARED");

            assertThat(ids(search(USER_A))).doesNotContain(hearing(6), hearing(7));
        }
    }

    /**
     * User Story 3 (FR-019 to FR-021) against generated stubs for a second synthetic court: hearing
     * n is in courtroom ((n - 1) mod 5) + 1, named "Courtroom 0r", and its displayed defendant's
     * surname is "Name" and (n of hearings + 1 - n) in three digits, so the surname order runs
     * opposite to n.
     */
    @Nested
    @DisplayName("Order and groups: failed hearings first")
    class OrderAndGroups {

        private static final String OU_CODE = "B01XX00";
        private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-000000000099");
        private static final int ROOMS = 5;

        @Test
        void search_with_three_failed_in_different_courtrooms_should_list_them_first_by_surname_then_courtroom_groups()
                throws Exception {
            final int count = 150;
            stubCourt(count);
            final UUID batch = batch(UUID.randomUUID(), USER_A, EARLIER, DAY);
            for (final int n : List.of(10, 21, 32)) {
                row(batch, generated(n), "TECHNICAL_FAILURE");
            }

            final JsonNode page1 = generatedSearch(1);
            final JsonNode page2 = generatedSearch(2);

            final List<UUID> expected = expectedOrder(count, Set.of(10, 21, 32));
            assertThat(expected.subList(0, 3)).containsExactly(generated(32), generated(21), generated(10));
            assertThat(page1.get("totalMatched").asInt()).isEqualTo(count);
            assertThat(page1.get("totalPages").asInt()).isEqualTo(2);
            assertThat(ids(page1)).isEqualTo(expected.subList(0, 100));
            assertThat(ids(page2)).isEqualTo(expected.subList(100, count));
            assertThat(labels(page1).subList(0, 3)).containsOnly(true);
            assertThat(labels(page1).subList(3, 100)).containsOnly(false);
            assertThat(groupRooms(page1)).containsExactly(room(2), room(1), room(5), room(1), room(2), room(3),
                    room(4));
            assertThat(groupSizes(page1)).containsExactly(1, 1, 1, 29, 29, 30, 9);
            assertThat(groupRooms(page2)).containsExactly(room(4), room(5));
            assertThat(groupSizes(page2)).containsExactly(21, 29);
            assertGroupsUnmixedAndNamed(page1);
            assertGroupsUnmixedAndNamed(page2);
        }

        @Test
        void search_with_a_courtroom_holding_labelled_and_unlabelled_rows_should_show_it_in_both_parts_unmixed()
                throws Exception {
            final int count = 15;
            stubCourt(count);
            final UUID batch = batch(UUID.randomUUID(), USER_A, EARLIER, DAY);
            row(batch, generated(1), "CONFLICT");
            row(batch, generated(6), "NOT_SHARED");

            final JsonNode body = generatedSearch(1);

            assertThat(ids(body)).isEqualTo(expectedOrder(count, Set.of(1, 6)));
            assertThat(groupRooms(body)).containsExactly(room(1), room(1), room(2), room(3), room(4), room(5));
            assertThat(groupSizes(body)).containsExactly(2, 1, 3, 3, 3, 3);
            assertThat(body.get("groups").get(0).get("hearings").valueStream()
                    .map(row -> UUID.fromString(row.get("hearingId").asString())).toList())
                    .containsExactly(generated(6), generated(1));
            assertGroupsUnmixedAndNamed(body);
        }

        @Test
        void search_with_120_labelled_should_fill_page_one_with_them_and_carry_20_to_page_two_before_the_groups()
                throws Exception {
            final int count = 150;
            stubCourt(count);
            final UUID batch = batch(UUID.randomUUID(), USER_A, EARLIER, DAY);
            final Set<Integer> failed = Set.copyOf(IntStream.rangeClosed(1, 120).boxed().toList());
            for (final int n : failed) {
                row(batch, generated(n), "TECHNICAL_FAILURE");
            }

            final JsonNode page1 = generatedSearch(1);
            final JsonNode page2 = generatedSearch(2);

            final List<UUID> expected = expectedOrder(count, failed);
            assertThat(ids(page1)).isEqualTo(expected.subList(0, 100));
            assertThat(labels(page1)).hasSize(100).containsOnly(true);
            assertThat(ids(page2)).isEqualTo(expected.subList(100, count));
            assertThat(labels(page2).subList(0, 20)).containsOnly(true);
            assertThat(labels(page2).subList(20, 50)).containsOnly(false);
            assertThat(groupRooms(page2).subList(groupRooms(page2).size() - ROOMS, groupRooms(page2).size()))
                    .containsExactly(room(1), room(2), room(3), room(4), room(5));
            assertThat(groupSizes(page2).subList(groupSizes(page2).size() - ROOMS, groupSizes(page2).size()))
                    .containsExactly(6, 6, 6, 6, 6);
            assertGroupsUnmixedAndNamed(page1);
            assertGroupsUnmixedAndNamed(page2);
        }

        private JsonNode generatedSearch(final int page) throws IOException, InterruptedException {
            return search(USER_A, "/hearings?ouCode=" + OU_CODE + "&hearingDate=2026-12-01&page=" + page);
        }

        /** The expected order: labelled by surname (n descending), then by courtroom and surname. */
        private static List<UUID> expectedOrder(final int count, final Set<Integer> failed) {
            final List<Integer> labelled = new ArrayList<>(failed);
            labelled.sort(Comparator.reverseOrder());
            final List<Integer> rest = new ArrayList<>(IntStream.rangeClosed(1, count)
                    .filter(n -> !failed.contains(n)).boxed().toList());
            rest.sort(Comparator.comparing(OrderAndGroups::roomNumber)
                    .thenComparing(Comparator.<Integer>reverseOrder()));
            final List<UUID> ids = new ArrayList<>();
            labelled.forEach(n -> ids.add(generated(n)));
            rest.forEach(n -> ids.add(generated(n)));
            return ids;
        }

        private static int roomNumber(final int n) {
            return (n - 1) % ROOMS + 1;
        }

        private static UUID room(final int number) {
            return UUID.fromString(String.format("22222222-2222-4222-8222-0000000099%02d", number));
        }

        private static void assertGroupsUnmixedAndNamed(final JsonNode body) {
            body.get("groups").valueStream().forEach(group -> {
                assertThat(group.get("hearingDate").asString()).isEqualTo("2026-12-01");
                final UUID roomId = UUID.fromString(group.get("courtRoomId").asString());
                assertThat(group.get("courtRoomName").asString())
                        .isEqualTo(String.format("Courtroom %02d", IntStream.rangeClosed(1, ROOMS)
                                .filter(r -> room(r).equals(roomId)).findFirst().orElseThrow()));
                assertThat(group.get("hearings").valueStream().map(row -> row.get("failedToShare").asBoolean())
                        .distinct().toList()).hasSize(1);
            });
        }

        private void stubCourt(final int count) {
            final StringBuilder rooms = new StringBuilder();
            for (int r = 1; r <= ROOMS; r++) {
                rooms.append(r > 1 ? "," : "").append(String.format(
                        "{\"id\":\"%s\",\"courtroomName\":\"Courtroom %02d\"}", room(r), r));
            }
            WIREMOCK.stubFor(get(urlPathEqualTo(COURTROOMS)).withQueryParam("oucode", equalTo(OU_CODE))
                    .atPriority(1)
                    .willReturn(okJson(String.format("{\"organisationunits\":[{\"id\":\"%s\",\"oucode\":\"%s\","
                            + "\"courtrooms\":[%s]}]}", COURT, OU_CODE, rooms))));

            final StringBuilder hearings = new StringBuilder();
            for (int n = 1; n <= count; n++) {
                hearings.append(n > 1 ? "," : "").append(listedHearing(n, count));
            }
            WIREMOCK.stubFor(get(urlPathEqualTo(LISTING)).withQueryParam("ouCode", equalTo(OU_CODE))
                    .withQueryParam("businessType", equalTo("ENF")).atPriority(1)
                    .willReturn(okJson(String.format("{\"results\":%d,\"pageCount\":1,\"hearings\":[%s]}", count,
                            hearings))));
            WIREMOCK.stubFor(get(urlPathEqualTo(LISTING)).withQueryParam("ouCode", equalTo(OU_CODE))
                    .withQueryParam("businessType", equalTo("ENF_AUTO")).atPriority(1)
                    .willReturn(okJson("{\"results\":0,\"pageCount\":1,\"hearings\":[]}")));

            for (int r = 1; r <= ROOMS; r++) {
                final int roomNumber = r;
                final String summaries = String.join(",", IntStream.rangeClosed(1, count)
                        .filter(n -> roomNumber(n) == roomNumber)
                        .mapToObj(n -> String.format("{\"id\":\"%s\",\"hasSharedResults\":false,"
                                + "\"hearingDays\":[{\"sittingDay\":\"2026-12-01T10:00:00.000Z\","
                                + "\"courtCentreId\":\"%s\",\"hasSharedResults\":false}],"
                                + "\"courtApplicationSummaries\":[]}", generated(n), COURT))
                        .toList());
                WIREMOCK.stubFor(get(urlPathEqualTo(HEARINGS)).withQueryParam("courtCentreId",
                                equalTo(COURT.toString()))
                        .withQueryParam("roomId", equalTo(room(r).toString())).atPriority(1)
                        .willReturn(okJson("{\"hearingSummaries\":[" + summaries + "]}")));
            }
        }

        private static String listedHearing(final int n, final int count) {
            return String.format("{\"id\":\"%s\",\"allocated\":true,\"type\":{\"description\":\"Enforcement\"},"
                            + "\"jurisdictionType\":\"MAGISTRATES\",\"courtCentreId\":\"%s\","
                            + "\"hearingDays\":[{\"hearingDate\":\"2026-12-01\",\"courtCentreId\":\"%s\","
                            + "\"courtRoomId\":\"%s\"}],\"hearingDayCount\":1,"
                            + "\"listedCases\":[{\"id\":\"%s\",\"caseIdentifier\":{\"caseReference\":\"SYN%06d\"},"
                            + "\"defendants\":[{\"id\":\"%s\",\"firstName\":\"Alex\",\"lastName\":\"Name%03d\","
                            + "\"offences\":[]}]}]}",
                    generated(n), COURT, COURT, room(roomNumber(n)),
                    UUID.fromString(String.format("44444444-4444-4444-8444-1%011d", n)), n,
                    UUID.fromString(String.format("55555555-5555-4555-8555-1%011d", n)), count + 1 - n);
        }

        private static UUID generated(final int number) {
            return UUID.fromString(String.format("33333333-3333-4333-8333-1%011d", number));
        }
    }

    @Test
    void search_should_leave_the_batch_store_unchanged() throws Exception {
        final UUID older = batch(UUID.randomUUID(), USER_A, EARLIER, DAY);
        final UUID newer = batch(UUID.randomUUID(), USER_B, LATER, DAY);
        row(older, hearing(1), "PENDING");
        row(older, hearing(2), "SUCCESS");
        row(older, hearing(3), "TECHNICAL_FAILURE");
        row(newer, hearing(3), "NOT_TAKEN");
        row(newer, hearing(9), "NOT_ELIGIBLE");
        final List<String> batchesBefore = batches();
        final List<String> rowsBefore = rows();

        search(USER_A);
        search(USER_B);

        assertThat(batches()).hasSize(2).isEqualTo(batchesBefore);
        assertThat(rows()).hasSize(5).isEqualTo(rowsBefore);
    }

    /** Every column of every batch, as JSON text. */
    private List<String> batches() {
        return jdbcClient.sql("SELECT row_to_json(b)::text FROM bulk_resulting b ORDER BY b.bulk_id")
                .query(String.class).list();
    }

    /** Every column of every batch hearing row, as JSON text. */
    private List<String> rows() {
        return jdbcClient.sql("""
                        SELECT row_to_json(h)::text FROM bulk_resulting_hearing h ORDER BY h.bulk_id, h.hearing_id
                        """)
                .query(String.class).list();
    }

    private JsonNode search(final String user) throws IOException, InterruptedException {
        return search(user, SEARCH_PATH);
    }

    private JsonNode search(final String user, final String path) throws IOException, InterruptedException {
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                        URI.create(baseUrl(port) + "/bulkresulting" + path))
                .header("CJSCPPUID", user).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return MAPPER.readTree(response.body());
    }

    private static List<JsonNode> rowsOf(final JsonNode body) {
        return body.get("groups").valueStream().flatMap(group -> group.get("hearings").valueStream()).toList();
    }

    private static List<UUID> ids(final JsonNode body) {
        return rowsOf(body).stream().map(row -> UUID.fromString(row.get("hearingId").asString())).toList();
    }

    private static List<Boolean> labels(final JsonNode body) {
        return rowsOf(body).stream().map(row -> row.get("failedToShare").asBoolean()).toList();
    }

    private static List<UUID> groupRooms(final JsonNode body) {
        return body.get("groups").valueStream().map(group -> UUID.fromString(group.get("courtRoomId").asString()))
                .toList();
    }

    private static List<Integer> groupSizes(final JsonNode body) {
        return body.get("groups").valueStream().map(group -> group.get("hearings").size()).toList();
    }

    /** The hearing's label, empty when the hearing is not listed. */
    private static Optional<Boolean> label(final JsonNode body, final UUID hearingId) {
        return rowsOf(body).stream().filter(row -> hearingId.toString().equals(row.get("hearingId").asString()))
                .findFirst().map(row -> row.get("failedToShare").asBoolean());
    }

    private static UUID hearing(final int number) {
        return UUID.fromString(String.format("33333333-3333-4333-8333-%012d", number));
    }

    private UUID batch(final UUID bulkId, final String createdBy, final OffsetDateTime createdAt,
                       final LocalDate hearingDay) {
        jdbcClient.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, created_at, request_hash, court_centre_id,
                                                    hearing_day, hearing_date, template, status,
                                                    template_validation_mode)
                        VALUES (:bulkId, :createdBy, :createdAt, 'hash', '11111111-1111-4111-8111-111111111111',
                                :hearingDay, :hearingDay, '[]'::jsonb, 'IN_PROGRESS', 'enforce')
                        """)
                .param("bulkId", bulkId)
                .param("createdBy", UUID.fromString(createdBy))
                .param("createdAt", createdAt)
                .param("hearingDay", hearingDay)
                .update();
        return bulkId;
    }

    private void owner(final UUID hearingId, final int version, final UUID bulkId) {
        jdbcClient.sql("""
                        INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
                        VALUES (:h, :d, :v, :b)
                        """)
                .param("h", hearingId)
                .param("d", DAY)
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

    private void row(final UUID bulkId, final UUID hearingId, final String status, final OffsetDateTime updatedAt) {
        jdbcClient.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, updated_at)
                        VALUES (:b, :h, :s, :u)
                        """)
                .param("b", bulkId)
                .param("h", hearingId)
                .param("s", status)
                .param("u", updatedAt)
                .update();
    }
}

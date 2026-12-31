package uk.gov.hmcts.cp.bulkresulting.cp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.hmcts.cp.bulkresulting.search.CandidateHearing;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.Court;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.search.port.HearingShareState;
import uk.gov.hmcts.cp.bulkresulting.search.port.ListingQuery;
import uk.gov.hmcts.cp.bulkresulting.search.port.ListingResult;

class ClientsTest {

    private static final CallerContext CALLER = new CallerContext("user-1", Optional.empty());

    private final WireMockServer wireMock = new WireMockServer(wireMockOptions());
    private CpHttpClient http;

    @BeforeEach
    void start() {
        wireMock.start();
        http = new CpHttpClient(baseUrl(wireMock), Duration.ofSeconds(1), Duration.ofSeconds(2), 1,
                Duration.ofMillis(1), Duration.ofMillis(1), wait -> {
        });
    }

    @AfterEach
    void stop() {
        wireMock.stop();
    }

    @Test
    void referencedata_should_map_the_matching_unit_and_its_rooms() {
        final UUID court = UUID.randomUUID();
        final UUID room = UUID.randomUUID();
        wireMock.stubFor(get(urlPathMatching(".*/courtrooms")).willReturn(okJson("{\"organisationunits\":["
                + "{\"id\":\"" + UUID.randomUUID() + "\",\"oucode\":\"X\"},"
                + "{\"id\":\"" + court + "\",\"oucode\":\"b01aa00\",\"courtrooms\":[{\"id\":\"" + room
                + "\",\"courtroomName\":\"Room 1\"},{\"courtroomName\":\"no id\"}]}]}")));

        final Optional<Court> result = new ReferenceDataClient(http).court("B01AA00", CALLER);

        assertThat(result).hasValueSatisfying(found -> {
            assertThat(found.courtCentreId()).isEqualTo(court);
            assertThat(found.courtRoomName(room)).contains("Room 1");
            assertThat(found.hasCourtRoom(UUID.randomUUID())).isFalse();
        });
    }

    @Test
    void referencedata_with_a_blank_or_missing_courtroom_name_should_know_the_room_without_a_name() {
        final UUID blank = UUID.randomUUID();
        final UUID missing = UUID.randomUUID();
        wireMock.stubFor(get(urlPathMatching(".*/courtrooms")).willReturn(okJson("{\"organisationunits\":["
                + "{\"id\":\"" + UUID.randomUUID() + "\",\"oucode\":\"B01AA00\",\"courtrooms\":["
                + "{\"id\":\"" + blank + "\",\"courtroomName\":\"   \"},{\"id\":\"" + missing + "\"}]}]}")));

        final Optional<Court> result = new ReferenceDataClient(http).court("B01AA00", CALLER);

        assertThat(result).hasValueSatisfying(found -> {
            assertThat(found.hasCourtRoom(blank)).isTrue();
            assertThat(found.hasCourtRoom(missing)).isTrue();
            assertThat(found.courtRoomName(blank)).isEmpty();
            assertThat(found.courtRoomName(missing)).isEmpty();
        });
    }

    @Test
    void referencedata_with_no_matching_unit_should_be_empty() {
        wireMock.stubFor(get(urlPathMatching(".*/courtrooms")).willReturn(okJson("{\"organisationunits\":[]}")));

        assertThat(new ReferenceDataClient(http).court("B01AA00", CALLER)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "{}", "{\"organisationunits\":null}", "{\"organisationunits\":{}}",
        "{\"organisationunits\":[{\"oucode\":\"B01AA00\"}]}",
        "{\"organisationunits\":[{\"id\":\"not-a-uuid\",\"oucode\":\"B01AA00\"}]}"})
    void referencedata_with_no_usable_courtrooms_answer_should_be_a_bad_response_not_an_unknown_court(final String body) {
        wireMock.stubFor(get(urlPathMatching(".*/courtrooms")).willReturn(okJson(body)));

        assertThatThrownBy(() -> new ReferenceDataClient(http).court("B01AA00", CALLER))
                .isInstanceOfSatisfying(CpDependencyException.class,
                        failure -> assertThat(failure.getKind()).isEqualTo(CpDependencyException.Kind.BAD_RESPONSE));
    }

    @Test
    void hearing_should_read_day_and_hearing_level_share_flags_and_applications() {
        final UUID dayShared = UUID.randomUUID();
        final UUID hearingShared = UUID.randomUUID();
        final UUID otherDayShared = UUID.randomUUID();
        final UUID withApplication = UUID.randomUUID();
        wireMock.stubFor(get(urlPathMatching(".*/hearing/hearings")).willReturn(okJson("{\"hearingSummaries\":["
                + summary(dayShared, false, "2026-12-01T10:00:00Z", true, false) + ","
                + summary(hearingShared, true, "2026-12-01T10:00:00Z", false, false) + ","
                + summary(otherDayShared, false, "2026-12-02T10:00:00Z", true, false) + ","
                + summary(withApplication, false, "bad", false, true) + ",{\"id\":\"not-a-uuid\"}]}")));

        final Map<UUID, HearingShareState> states = new HearingQueryClient(http).shareStates(LocalDate.of(2026, 12, 1), UUID.randomUUID(),
                UUID.randomUUID(), CALLER);

        assertThat(states).hasSize(4);
        assertThat(states.get(dayShared).isEligible()).isFalse();
        assertThat(states.get(hearingShared).sharedForDay()).isTrue();
        assertThat(states.get(otherDayShared).isEligible()).isTrue();
        assertThat(states.get(withApplication).hasApplication()).isTrue();
    }

    @Test
    void hearing_with_no_summaries_should_be_empty() {
        wireMock.stubFor(get(urlPathMatching(".*/hearing/hearings")).willReturn(okJson("{}")));

        assertThat(new HearingQueryClient(http).shareStates(LocalDate.of(2026, 12, 1), UUID.randomUUID(),
                UUID.randomUUID(), CALLER)).isEmpty();
    }

    private static String summary(final UUID id, final boolean shared, final String sittingDay,
                                  final boolean dayShared, final boolean application) {
        return "{\"id\":\"" + id + "\",\"hasSharedResults\":" + shared + ",\"hearingDays\":[{\"sittingDay\":\""
                + sittingDay + "\",\"hasSharedResults\":" + dayShared + "}],\"courtApplicationSummaries\":"
                + (application ? "[{}]" : "[]") + "}";
    }

    @Test
    void progression_should_read_related_urn_and_treat_an_empty_body_as_none() {
        final UUID withNumber = UUID.randomUUID();
        final UUID without = UUID.randomUUID();
        final UUID notFound = UUID.randomUUID();
        final UUID missing = UUID.randomUUID();
        wireMock.stubFor(get(urlPathEqualTo("/progression-query-api/query/api/rest/progression/prosecutioncases/"
                + withNumber)).willReturn(okJson("{\"prosecutionCase\":{\"relatedUrn\":\"ACC1\"}}")));
        wireMock.stubFor(get(urlPathEqualTo("/progression-query-api/query/api/rest/progression/prosecutioncases/"
                + without)).willReturn(okJson("{\"prosecutionCase\":{}}")));
        // Progression's own answer for a case it does not know: an empty object.
        wireMock.stubFor(get(urlPathEqualTo("/progression-query-api/query/api/rest/progression/prosecutioncases/"
                + notFound)).willReturn(okJson("{}")));
        wireMock.stubFor(get(urlPathEqualTo("/progression-query-api/query/api/rest/progression/prosecutioncases/"
                + missing)).willReturn(aResponse().withStatus(200)));
        final ProgressionClient client = new ProgressionClient(http);

        assertThat(client.accountNumber(withNumber, CALLER)).contains("ACC1");
        assertThat(client.accountNumber(without, CALLER)).isEmpty();
        assertThat(client.accountNumber(notFound, CALLER)).isEmpty();
        assertThat(client.accountNumber(missing, CALLER)).isEmpty();
    }

    @Test
    void progression_should_ask_for_the_v2_query() {
        final UUID caseId = UUID.randomUUID();
        final String path = "/progression-query-api/query/api/rest/progression/prosecutioncases/" + caseId;
        wireMock.stubFor(get(urlPathEqualTo(path)).willReturn(okJson("{\"prosecutionCase\":{}}")));

        new ProgressionClient(http).accountNumber(caseId, CALLER);

        wireMock.verify(getRequestedFor(urlPathEqualTo(path))
                .withHeader("Accept", equalTo("application/vnd.progression.query.prosecutioncase-v2+json")));
    }

    @Test
    void listing_should_map_hearings_and_skip_those_without_an_id_or_day() {
        final UUID hearingId = UUID.randomUUID();
        final UUID hearingRoom = UUID.randomUUID();
        wireMock.stubFor(get(urlPathMatching(".*/range-search")).willReturn(okJson("{\"results\":7,\"hearings\":["
                + "{\"id\":\"" + hearingId + "\",\"courtRoomId\":\"" + hearingRoom + "\",\"type\":{\"description\":\"Enf\"},"
                + "\"hearingDays\":[{\"hearingDate\":\"2026-12-01\"}],"
                + "\"listedCases\":[{\"id\":\"" + UUID.randomUUID() + "\",\"defendants\":[{\"id\":\""
                + UUID.randomUUID() + "\",\"offences\":[{\"id\":\"" + UUID.randomUUID() + "\"},{\"no\":\"id\"}]},"
                + "{\"no\":\"id\"}]},{\"no\":\"id\"}]},"
                + "{\"id\":\"" + UUID.randomUUID() + "\",\"hearingDays\":[]},"
                + "{\"hearingDays\":[{\"hearingDate\":\"2026-12-01\"}]}]}")));

        final ListingResult result = new ListingClient(http).rangeSearch(new ListingQuery("B01AA00",
                LocalDate.of(2026, 12, 1), Optional.empty(), Optional.empty(), "ENF"), CALLER);

        assertThat(result.results()).isEqualTo(7);
        wireMock.verify(getRequestedFor(urlPathMatching(".*/range-search"))
                .withQueryParam("startDate", equalTo("2026-12-01"))
                .withQueryParam("endDate", equalTo("2026-12-01")));
        assertThat(result.hearings()).singleElement().satisfies(hearing -> {
            final CandidateHearing candidate = hearing;
            assertThat(candidate.courtRoomId()).contains(hearingRoom);
            assertThat(candidate.hearingDayCount()).isEmpty();
            assertThat(candidate.isMultiDay()).isFalse();
            assertThat(candidate.cases()).singleElement().satisfies(listedCase -> {
                assertThat(listedCase.urn()).isNull();
                assertThat(listedCase.defendants()).singleElement()
                        .satisfies(defendant -> assertThat(defendant.offences()).hasSize(1));
            });
        });
    }

    @Test
    void listing_with_an_empty_body_should_fail_as_a_bad_response() {
        wireMock.stubFor(get(urlPathMatching(".*/range-search")).willReturn(aResponse().withStatus(200)));

        assertListingBadResponse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"hearings\":[]}",
        "{\"results\":null,\"hearings\":[]}",
        "{\"results\":\"7\",\"hearings\":[]}",
        "{\"results\":7.5,\"hearings\":[]}",
        "{\"results\":1,\"pageCount\":\"1\",\"hearings\":[]}",
        "{\"results\":1,\"pageCount\":1.5,\"hearings\":[]}",
        "{\"results\":99999999999999999999,\"hearings\":[]}",
        "{\"results\":1,\"pageCount\":3000000000,\"hearings\":[]}",
        "{\"results\":-1,\"hearings\":[]}",
        "{\"results\":1,\"pageCount\":-1,\"hearings\":[]}"
    })
    void listing_with_no_usable_total_or_page_count_should_fail_as_a_bad_response(final String body) {
        wireMock.stubFor(get(urlPathMatching(".*/range-search")).willReturn(okJson(body)));

        assertListingBadResponse();
    }

    @Test
    void listing_should_read_the_page_count_when_present() {
        wireMock.stubFor(get(urlPathMatching(".*/range-search"))
                .willReturn(okJson("{\"results\":3,\"pageCount\":2,\"hearings\":[]}")));

        final ListingResult result = new ListingClient(http).rangeSearch(listingQuery(), CALLER);

        assertThat(result.results()).isEqualTo(3);
        assertThat(result.pageCount()).contains(2);
    }

    @Test
    void listing_without_a_page_count_should_have_none() {
        wireMock.stubFor(get(urlPathMatching(".*/range-search")).willReturn(okJson("{\"results\":0}")));

        final ListingResult result = new ListingClient(http).rangeSearch(listingQuery(), CALLER);

        assertThat(result.results()).isZero();
        assertThat(result.pageCount()).isEmpty();
        assertThat(result.hearings()).isEmpty();
    }

    @Test
    void listing_with_a_null_page_count_should_have_none() {
        wireMock.stubFor(get(urlPathMatching(".*/range-search"))
                .willReturn(okJson("{\"results\":1,\"pageCount\":null,\"hearings\":[]}")));

        final ListingResult result = new ListingClient(http).rangeSearch(listingQuery(), CALLER);

        assertThat(result.results()).isEqualTo(1);
        assertThat(result.pageCount()).isEmpty();
    }

    private static ListingQuery listingQuery() {
        return new ListingQuery("B01AA00", LocalDate.of(2026, 12, 1), Optional.of(UUID.randomUUID()),
                Optional.of("AM"), "ENF");
    }

    private void assertListingBadResponse() {
        assertThatThrownBy(() -> new ListingClient(http).rangeSearch(listingQuery(), CALLER))
                .isInstanceOfSatisfying(CpDependencyException.class, failure -> {
                    assertThat(failure.getKind()).isEqualTo(CpDependencyException.Kind.BAD_RESPONSE);
                    assertThat(failure.getDependency()).isEqualTo("listing");
                });
    }
}

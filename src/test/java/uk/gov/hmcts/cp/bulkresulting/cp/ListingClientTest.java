package uk.gov.hmcts.cp.bulkresulting.cp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.ListedHearings;

/**
 * Listing's range search for the submit (003 consumed read 5): every listed hearing id of one bulk
 * business type at the court on the date, and whether listing's answer was truncated. Values are
 * synthetic.
 */
@DisplayName("Listing's range search for the submit")
class ListingClientTest {

    private static final String PATH = "/listing-query-api/query/api/rest/listing/hearings/range-search";
    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final CallerContext CALLER = new CallerContext(USER, Optional.of("correlation-1"));
    private static final LocalDate DATE = LocalDate.of(2026, 12, 1);
    private static final UUID WITH_DAY = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final UUID WITHOUT_DAY = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000002");

    private static final int ATTEMPTS = 3;

    private final WireMockServer wireMock = new WireMockServer(wireMockOptions());
    private ListingClient client;

    @BeforeEach
    void start() {
        wireMock.start();
        client = new ListingClient(new CpHttpClient(baseUrl(wireMock), Duration.ofSeconds(1), Duration.ofSeconds(2), ATTEMPTS,
                Duration.ofMillis(1), Duration.ofMillis(1), wait -> {
                }));
    }

    @AfterEach
    void stop() {
        wireMock.stop();
    }

    private void answer(final String body) {
        wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson(body)));
    }

    private static String listed(final String results, final String pageCount, final String hearings) {
        return "{\"results\": " + results + ", \"pageCount\": " + pageCount + ", \"hearings\": " + hearings + "}";
    }

    private static String bothHearings() {
        return "[{\"id\": \"" + WITH_DAY + "\", \"hearingDays\": [{\"hearingDate\": \"2026-12-01\"}]},"
                + " {\"id\": \"" + WITHOUT_DAY + "\"}]";
    }

    private ListedHearings read() {
        return client.listed("B01ZZ00", DATE, "ENF", CALLER);
    }

    private void assertMalformed() {
        assertThatThrownBy(this::read).isInstanceOfSatisfying(CpDependencyException.class, failure -> {
            assertThat(failure.getKind()).isEqualTo(CpDependencyException.Kind.BAD_RESPONSE);
            assertThat(failure.getDependency()).isEqualTo("listing");
        });
    }

    @Nested
    @DisplayName("Listed hearing ids")
    class Listed {

        @Test
        void listed_should_search_one_business_type_at_the_court_on_the_date_as_the_submitter() {
            answer(listed("2", "1", bothHearings()));

            read();

            wireMock.verify(1, getRequestedFor(urlPathEqualTo(PATH))
                    .withQueryParam("allocated", equalTo("true"))
                    .withQueryParam("jurisdictionType", equalTo("MAGISTRATES"))
                    .withQueryParam("ouCode", equalTo("B01ZZ00"))
                    .withQueryParam("startDate", equalTo("2026-12-01"))
                    .withQueryParam("endDate", equalTo("2026-12-01"))
                    .withQueryParam("businessType", equalTo("ENF"))
                    .withQueryParam("useMaxPageSize", equalTo("true"))
                    .withQueryParam("courtRoomId", absent())
                    .withQueryParam("courtSession", absent())
                    .withHeader("Accept", equalTo("application/vnd.listing.search.hearings+json"))
                    .withHeader("CJSCPPUID", equalTo(USER))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo("correlation-1")));
        }

        @Test
        void listed_should_count_every_hearing_id_with_or_without_a_hearing_day() {
            answer(listed("2", "1", bothHearings()));

            assertThat(read()).isEqualTo(new ListedHearings(Set.of(WITH_DAY, WITHOUT_DAY), false));
        }

        @Test
        void listed_with_a_second_page_should_be_truncated() {
            answer(listed("5000", "2", bothHearings()));

            assertThat(read().truncated()).isTrue();
        }

        @Test
        void listed_with_4000_results_on_one_page_should_not_be_truncated() {
            answer(listed("4000", "1", bothHearings()));

            final ListedHearings listed = read();

            assertThat(listed.truncated()).isFalse();
            assertThat(listed.hearingIds()).containsExactlyInAnyOrder(WITH_DAY, WITHOUT_DAY);
        }

        @Test
        void listed_with_more_results_than_entries_on_one_page_should_not_be_truncated() {
            answer(listed("7", "1", bothHearings()));

            final ListedHearings listed = read();

            assertThat(listed.truncated()).isFalse();
            assertThat(listed.hearingIds()).hasSize(2);
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"results\": 0, \"pageCount\": 0}", "{\"results\": 0, \"pageCount\": 0, \"hearings\": null}",
            "{\"results\": 0, \"pageCount\": 0, \"hearings\": []}"})
        void listed_with_no_hearings_should_list_none(final String body) {
            answer(body);

            assertThat(read()).isEqualTo(new ListedHearings(Set.of(), false));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"pageCount\": 1, \"hearings\": []}", "{\"results\": null, \"pageCount\": 1}",
            "{\"results\": \"2\", \"pageCount\": 1}", "{\"results\": 2.5, \"pageCount\": 1}",
            "{\"results\": 2}", "{\"results\": 2, \"pageCount\": null}", "{\"results\": 2, \"pageCount\": \"1\"}",
            "{\"results\": 2, \"pageCount\": 1.5}", "[]"})
        void listed_without_whole_number_results_and_page_count_should_fail(final String body) {
            answer(body);

            assertMalformed();
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"results\": -1, \"pageCount\": -1, \"hearings\": []}",
            "{\"results\": -1, \"pageCount\": 1, \"hearings\": []}", "{\"results\": 0, \"pageCount\": -1}"})
        void listed_with_a_negative_results_or_page_count_should_fail(final String body) {
            answer(body);

            assertMalformed();
        }

        @ParameterizedTest
        @ValueSource(strings = {"[{\"hearingDays\": []}]", "[{\"id\": \"not-a-uuid\"}]", "[{\"id\": null}]",
            "[{\"id\": 42}]", "[\"aaaaaaaa-0000-4000-8000-000000000001\"]", "{\"id\": \"aaaaaaaa-0000-4000-8000-000000000001\"}"})
        void listed_with_an_entry_without_a_uuid_id_or_hearings_not_an_array_should_fail(final String hearings) {
            answer(listed("1", "1", hearings));

            assertMalformed();
        }

        @Test
        void listed_with_no_body_should_fail() {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(200)));

            assertMalformed();
        }
    }

    @Nested
    @DisplayName("Failure mapping (FR-030)")
    class FailureMapping {

        private void assertFailure(final CpDependencyException.Kind kind) {
            assertThatThrownBy(ListingClientTest.this::read).isInstanceOfSatisfying(CpDependencyException.class, failure -> {
                assertThat(failure.getKind()).isEqualTo(kind);
                assertThat(failure.getDependency()).isEqualTo("listing");
            });
        }

        @ParameterizedTest
        @ValueSource(ints = {401, 403})
        void listed_refused_should_be_access_denied(final int status) {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(status)));

            assertFailure(CpDependencyException.Kind.ACCESS_DENIED);
            wireMock.verify(1, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @ParameterizedTest
        @ValueSource(ints = {408, 429, 503, 504})
        void listed_with_no_answer_after_the_retries_should_be_unavailable(final int status) {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(status)));

            assertFailure(CpDependencyException.Kind.UNAVAILABLE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void listed_with_a_reset_connection_after_the_retries_should_be_unavailable() {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertFailure(CpDependencyException.Kind.UNAVAILABLE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void listed_with_a_server_error_after_the_retries_should_fail() {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(500)));

            assertFailure(CpDependencyException.Kind.BAD_RESPONSE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void listed_not_found_should_fail() {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(404)));

            assertFailure(CpDependencyException.Kind.BAD_RESPONSE);
            wireMock.verify(1, getRequestedFor(urlPathEqualTo(PATH)));
        }
    }
}

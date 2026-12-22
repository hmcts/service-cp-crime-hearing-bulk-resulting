package uk.gov.hmcts.cp.bulkresulting.cp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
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
import java.util.List;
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
import uk.gov.hmcts.cp.bulkresulting.submit.HearingFacts;

/**
 * Hearing's {@code hearing.get.hearing} for the submit (003 consumed read 3): the court centre and
 * sitting days for the court checks, and the case and person ids. Values are synthetic.
 */
@DisplayName("Hearing's get.hearing for the submit")
class HearingClientTest {

    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final CallerContext CALLER = new CallerContext(USER, Optional.of("correlation-1"));
    private static final UUID HEARING = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final UUID COURT = UUID.fromString("c0000000-0000-4000-8000-000000000001");
    private static final UUID CASE = UUID.fromString("cccccccc-0000-4000-8000-000000000001");
    private static final UUID DEFENDANT = UUID.fromString("dddddddd-0000-4000-8000-000000000001");
    private static final String PATH = "/hearing-query-api/query/api/rest/hearing/hearings/" + HEARING;
    private static final String CASES = """
            "prosecutionCases": [{"id": "%s", "defendants": [{"id": "%s"}]}]""".formatted(CASE, DEFENDANT);

    private static final int ATTEMPTS = 3;

    private final WireMockServer wireMock = new WireMockServer(wireMockOptions());
    private HearingClient client;

    @BeforeEach
    void start() {
        wireMock.start();
        client = new HearingClient(new CpHttpClient(baseUrl(wireMock), Duration.ofSeconds(1), Duration.ofSeconds(2), ATTEMPTS,
                Duration.ofMillis(1), Duration.ofMillis(1), wait -> {
                }));
    }

    @AfterEach
    void stop() {
        wireMock.stop();
    }

    private void answer(final String hearing) {
        wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson("{\"hearing\": " + hearing + "}")));
    }

    private static String hearingAt(final String courtCentre, final String hearingDays) {
        return "{\"id\": \"" + HEARING + "\", " + courtCentre + ", " + hearingDays + ", " + CASES + "}";
    }

    private static String courtCentre(final String id) {
        return "\"courtCentre\": {\"id\": " + id + ", \"name\": \"Synthetic Magistrates' Court\"}";
    }

    private static String days(final String... sittingDays) {
        return "\"hearingDays\": [" + String.join(", ", List.of(sittingDays).stream()
                .map(day -> "{\"sittingDay\": " + day + ", \"listingSequence\": 1}").toList()) + "]";
    }

    private Optional<HearingFacts> read() {
        return client.hearing(HEARING, CALLER);
    }

    private void assertMalformed() {
        assertThatThrownBy(this::read).isInstanceOfSatisfying(CpDependencyException.class, failure -> {
            assertThat(failure.getKind()).isEqualTo(CpDependencyException.Kind.BAD_RESPONSE);
            assertThat(failure.getDependency()).isEqualTo("hearing");
        });
    }

    @Nested
    @DisplayName("Court checks' facts")
    class CourtFacts {

        @Test
        void hearing_should_be_read_with_its_court_centre_and_each_sitting_days_date() {
            answer(hearingAt(courtCentre("\"" + COURT + "\""),
                    days("\"2026-12-01T10:00:00.000Z\"", "\"2026-12-02T09:30:00Z\"", "\"2026-12-03\"")));

            final Optional<HearingFacts> facts = read();

            assertThat(facts).hasValueSatisfying(found -> {
                assertThat(found.hearingId()).isEqualTo(HEARING);
                assertThat(found.courtCentreId()).isEqualTo(COURT);
                assertThat(found.sittingDates()).containsExactly(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 2),
                        LocalDate.of(2026, 12, 3));
                assertThat(found.caseIds()).containsExactly(CASE);
                assertThat(found.personIds()).isEqualTo(Set.of(DEFENDANT));
            });
            wireMock.verify(1, getRequestedFor(urlPathEqualTo(PATH))
                    .withHeader("Accept", equalTo("application/vnd.hearing.get.hearing+json"))
                    .withHeader("CJSCPPUID", equalTo(USER))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo("correlation-1")));
        }

        @Test
        void hearing_with_no_hearing_days_should_have_no_sitting_dates() {
            answer(hearingAt(courtCentre("\"" + COURT + "\""), days()));

            assertThat(read()).hasValueSatisfying(found -> assertThat(found.sittingDates()).isEmpty());
        }

        @Test
        void hearing_without_a_court_centre_should_fail() {
            answer("{\"id\": \"" + HEARING + "\", " + days("\"2026-12-01T10:00:00.000Z\"") + "}");

            assertMalformed();
        }

        @ParameterizedTest
        @ValueSource(strings = {"null", "\"not-a-uuid\"", "42", "\"\""})
        void hearing_whose_court_centre_id_is_missing_or_not_a_uuid_should_fail(final String id) {
            answer(hearingAt(courtCentre(id), days("\"2026-12-01T10:00:00.000Z\"")));

            assertMalformed();
        }

        @ParameterizedTest
        @ValueSource(strings = {"\"courtCentre\": \"c0000000-0000-4000-8000-000000000001\"",
            "\"courtCentre\": {\"name\": \"Synthetic\"}"})
        void hearing_whose_court_centre_is_not_an_object_with_an_id_should_fail(final String courtCentre) {
            answer(hearingAt(courtCentre, days("\"2026-12-01T10:00:00.000Z\"")));

            assertMalformed();
        }

        @ParameterizedTest
        @ValueSource(strings = {"\"hearingDays\": {\"sittingDay\": \"2026-12-01T10:00:00.000Z\"}",
            "\"hearingDays\": \"2026-12-01\"", "\"hearingDays\": null", "\"notHearingDays\": []"})
        void hearing_whose_hearing_days_are_not_an_array_should_fail(final String hearingDays) {
            answer(hearingAt(courtCentre("\"" + COURT + "\""), hearingDays));

            assertMalformed();
        }

        @ParameterizedTest
        @ValueSource(strings = {"\"2026-12-1\"", "\"2026-12\"", "\"\"", "\"01/12/2026 10:00\"", "\"2026-13-01T10:00Z\"",
            "\"Tuesday 1 December\"", "20261201", "null"})
        void hearing_with_a_sitting_day_under_ten_characters_or_not_starting_with_an_iso_date_should_fail(
                final String sittingDay) {
            answer(hearingAt(courtCentre("\"" + COURT + "\""), days("\"2026-12-01T10:00:00.000Z\"", sittingDay)));

            assertMalformed();
        }

        @Test
        void hearing_with_a_hearing_day_without_a_sitting_day_should_fail() {
            answer(hearingAt(courtCentre("\"" + COURT + "\""), "\"hearingDays\": [{\"listingSequence\": 1}]"));

            assertMalformed();
        }

        @ParameterizedTest
        @ValueSource(strings = {"[]", "[{\"hearing\": {}}]", "\"hearing\"", "42", "true"})
        void answer_that_is_not_an_object_should_fail_not_be_read_as_no_hearing(final String body) {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson(body)));

            assertMalformed();
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "   ", "null", " null "})
        void empty_or_null_answer_should_fail_not_be_read_as_no_hearing(final String body) {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody(body)));

            assertMalformed();
        }

        @Test
        void hearing_that_hearing_does_not_return_should_be_absent() {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(404)));

            assertThat(read()).isEmpty();
        }
    }

    @Nested
    @DisplayName("Failure mapping (FR-030)")
    class FailureMapping {

        private void assertFailure(final CpDependencyException.Kind kind) {
            assertThatThrownBy(HearingClientTest.this::read).isInstanceOfSatisfying(CpDependencyException.class, failure -> {
                assertThat(failure.getKind()).isEqualTo(kind);
                assertThat(failure.getDependency()).isEqualTo("hearing");
            });
        }

        @ParameterizedTest
        @ValueSource(ints = {401, 403})
        void hearing_refused_should_be_access_denied(final int status) {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(status)));

            assertFailure(CpDependencyException.Kind.ACCESS_DENIED);
            wireMock.verify(1, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @ParameterizedTest
        @ValueSource(ints = {408, 429, 503, 504})
        void hearing_with_no_answer_after_the_retries_should_be_unavailable(final int status) {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(status)));

            assertFailure(CpDependencyException.Kind.UNAVAILABLE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void hearing_with_a_reset_connection_after_the_retries_should_be_unavailable() {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertFailure(CpDependencyException.Kind.UNAVAILABLE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void hearing_with_a_server_error_after_the_retries_should_fail() {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(500)));

            assertFailure(CpDependencyException.Kind.BAD_RESPONSE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }
    }
}

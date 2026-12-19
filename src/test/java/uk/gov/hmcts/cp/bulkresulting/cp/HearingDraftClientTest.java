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
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;

/** Hearing's draft read, {@code hearing.get-draft-result-v2}, classified as contracts/consumed-apis.md says. */
class HearingDraftClientTest {

    private static final UUID HEARING = UUID.fromString("33333333-3333-4333-8333-000000000001");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final String PATH = "/hearing-query-api/query/api/rest/hearing/hearings/" + HEARING
            + "/2026-12-01/draft-result";
    private static final String ACCEPT = "application/vnd.hearing.get-draft-result-v2+json";
    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final CallerContext CALLER = new CallerContext(USER, Optional.of("correlation-1"));
    private static final int ATTEMPTS = 2;
    private static final String LINES = "\"resultLines\":{\"99999999-9999-4999-8999-000000000001\":"
            + "{\"resultLineId\":\"99999999-9999-4999-8999-000000000001\"}}";

    private final WireMockServer wireMock = new WireMockServer(wireMockOptions());
    private HearingDraftClient client;

    @BeforeEach
    void start() {
        wireMock.start();
        client = new HearingDraftClient(new CpHttpClient(baseUrl(wireMock), Duration.ofSeconds(1),
                Duration.ofSeconds(2), ATTEMPTS, Duration.ofMillis(1), Duration.ofMillis(1), wait -> {
                }));
    }

    @AfterEach
    void stop() {
        wireMock.stop();
    }

    private void answer(final String body) {
        wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    private void answerStatus(final int status) {
        wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(status)));
    }

    private void assertFails(final CpDependencyException.Kind kind) {
        assertThatThrownBy(() -> client.draft(HEARING, DAY, CALLER))
                .isInstanceOfSatisfying(CpDependencyException.class, failure -> {
                    assertThat(failure.getKind()).isEqualTo(kind);
                    assertThat(failure.getDependency()).isEqualTo("hearing");
                });
    }

    @Nested
    @DisplayName("The answer")
    class Answer {

        @Test
        void draft_with_a_whole_number_version_should_be_a_draft_with_that_version() {
            answer("{\"version\":3,\"targets\":[{\"targetId\":\"t\"}]," + LINES + ",\"hearingId\":\"" + HEARING
                    + "\"}");

            assertThat(client.draft(HEARING, DAY, CALLER)).isEqualTo(new HearingDraft.Versioned(3));
        }

        @Test
        void draft_saved_with_no_day_and_read_for_the_searched_day_should_be_a_draft_with_its_version() {
            // A legacy draft stored with no day matches every day; hearing answers it with a null day.
            answer("{\"version\":4,\"hearingDay\":null,\"targets\":[]," + LINES + ",\"hearingId\":\"" + HEARING
                    + "\"}");

            assertThat(client.draft(HEARING, DAY, CALLER)).isEqualTo(new HearingDraft.Versioned(4));
        }

        @Test
        void draft_with_a_string_body_and_object_metadata_and_no_version_should_be_a_draft_that_is_not_bulks() {
            answer("{\"body\":\"H4sIAAAAAAAA\",\"__metadata__\":{\"compressed\":true}}");

            assertThat(client.draft(HEARING, DAY, CALLER)).isEqualTo(new HearingDraft.NotBulks());
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"targets\":[]}", "{\"targets\":[{\"targetId\":\"t\"}]}"})
        void draft_with_a_targets_array_and_no_version_should_be_no_draft(final String body) {
            answer(body);

            assertThat(client.draft(HEARING, DAY, CALLER)).isEqualTo(new HearingDraft.None(0));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"version\":5,\"resultLines\":{}}", "{\"version\":5,\"hearingId\":\"x\"}"})
        void draft_with_a_whole_number_version_and_no_result_lines_should_be_no_draft_with_that_version(
                final String body) {
            // A clerk deleted bulk's results: hearing keeps the draft, empty, at a higher version.
            answer(body);

            assertThat(client.draft(HEARING, DAY, CALLER)).isEqualTo(new HearingDraft.None(5));
        }

        @Test
        void draft_with_a_whole_number_version_and_an_empty_result_lines_array_should_be_a_draft_with_that_version() {
            // Only resultLines absent or an empty object is an empty draft (plan.md, Draft rule).
            answer("{\"version\":5,\"resultLines\":[]}");

            assertThat(client.draft(HEARING, DAY, CALLER)).isEqualTo(new HearingDraft.Versioned(5));
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "null", "{}", "[]", "{\"version\":\"3\",\"targets\":[]}",
            "{\"version\":2.5,\"targets\":[]}", "{\"version\":null,\"targets\":[]}",
            "{\"version\":99999999999,\"targets\":[]}", "{\"targets\":{}}", "{\"body\":\"x\"}",
            "{\"body\":{},\"__metadata__\":{}}", "{\"body\":\"x\",\"__metadata__\":\"y\"}", "{\"other\":1}"})
        void draft_with_an_unusable_answer_should_fail_with_a_bad_response(final String body) {
            answer(body);

            assertFails(CpDependencyException.Kind.BAD_RESPONSE);
        }
    }

    @Nested
    @DisplayName("Failures")
    class Failures {

        @ParameterizedTest
        @ValueSource(ints = {401, 403})
        void draft_refused_should_fail_access_denied(final int status) {
            answerStatus(status);

            assertFails(CpDependencyException.Kind.ACCESS_DENIED);
        }

        @ParameterizedTest
        @ValueSource(ints = {408, 429, 503, 504})
        void draft_unavailable_after_the_retries_should_fail_unavailable(final int status) {
            answerStatus(status);

            assertFails(CpDependencyException.Kind.UNAVAILABLE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void draft_with_the_connection_reset_should_fail_unavailable() {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertFails(CpDependencyException.Kind.UNAVAILABLE);
        }

        @ParameterizedTest
        @ValueSource(ints = {500, 502, 404})
        void draft_failing_should_fail_with_a_bad_response(final int status) {
            answerStatus(status);

            assertFails(CpDependencyException.Kind.BAD_RESPONSE);
        }
    }

    @Nested
    @DisplayName("The request")
    class Request {

        @Test
        void draft_should_be_read_as_the_user_with_the_day_in_the_path_and_the_vendor_media_type() {
            answer("{\"targets\":[]}");

            client.draft(HEARING, DAY, CALLER);

            wireMock.verify(1, getRequestedFor(urlPathEqualTo(PATH))
                    .withHeader("Accept", equalTo(ACCEPT))
                    .withHeader("CJSCPPUID", equalTo(USER))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo("correlation-1")));
        }

        @Test
        void draft_should_not_be_cached() {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson("{\"targets\":[]}")));

            client.draft(HEARING, DAY, CALLER);
            client.draft(HEARING, DAY, CALLER);

            wireMock.verify(2, getRequestedFor(urlPathEqualTo(PATH)));
        }
    }
}

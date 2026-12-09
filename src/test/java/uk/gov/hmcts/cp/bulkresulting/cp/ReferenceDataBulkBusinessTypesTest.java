package uk.gov.hmcts.cp.bulkresulting.cp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.bulkresulting.support.LoopbackWireMock.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.LoopbackWireMock.loopbackOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;

/**
 * Reference data's rota business types marked as bulk resulting, read as contracts/consumed-apis.md
 * says and held for 5 minutes in one shared entry.
 */
@DisplayName("Reference data's bulk business types")
class ReferenceDataBulkBusinessTypesTest {

    private static final String PATH = "/referencedata-query-api/query/api/rest/referencedata/rota-business-types";
    private static final String ACCEPT = "application/vnd.referencedata.query.rota-business-types+json";
    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final String OTHER_USER = "88888888-8888-4888-8888-888888888888";
    private static final CallerContext CALLER = new CallerContext(USER, Optional.of("correlation-1"));
    private static final CallerContext OTHER_CALLER = new CallerContext(OTHER_USER, Optional.empty());
    private static final int ATTEMPTS = 2;
    private static final String BULK_TYPES = types(entry("ENF", "true"), entry("ENF_AUTO", "true"));

    private final WireMockServer wireMock = new WireMockServer(loopbackOptions());
    private final AtomicLong nanos = new AtomicLong(1_000L);
    private ReferenceDataBulkBusinessTypes adapter;

    @BeforeEach
    void start() {
        wireMock.start();
        adapter = new ReferenceDataBulkBusinessTypes(new CpHttpClient(baseUrl(wireMock), Duration.ofSeconds(1),
                Duration.ofSeconds(2), ATTEMPTS, Duration.ofMillis(1), Duration.ofMillis(1), wait -> {
                }), nanos::get);
    }

    @AfterEach
    void stop() {
        wireMock.stop();
    }

    private static String entry(final String code, final String flag) {
        return "{\"id\":\"" + code + "-id\",\"seqNum\":1,\"typeCode\":\"" + code
                + "\",\"typeDescription\":\"Synthetic " + code + "\",\"slot\":10,\"duration\":60,"
                + "\"validFrom\":\"2020-01-01\",\"jurisdiction\":\"MAGISTRATES\""
                + (flag == null ? "" : ",\"bulkResulting\":" + flag) + "}";
    }

    private static String types(final String... entries) {
        return "{\"rotaBusinessTypes\":[" + String.join(",", entries) + "]}";
    }

    private void answer(final String body) {
        wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    private void answerStatus(final int status) {
        wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(status)));
    }

    private void assertFails(final CpDependencyException.Kind kind) {
        assertThatThrownBy(() -> adapter.current(CALLER))
                .isInstanceOfSatisfying(CpDependencyException.class, failure -> {
                    assertThat(failure.getKind()).isEqualTo(kind);
                    assertThat(failure.getDependency()).isEqualTo("referencedata");
                });
    }

    private void advance(final Duration by) {
        nanos.addAndGet(by.toNanos());
    }

    @Nested
    @DisplayName("The answer")
    class Answer {

        @Test
        void current_with_mixed_flags_should_keep_only_the_entries_reference_data_marks_as_bulk_resulting() {
            answer(types(entry("ENF", "true"), entry("REM", "false"), entry("ENF_AUTO", "true"),
                    entry("APP", null), entry("CRT", "\"true\""), entry("FAM", "null")));

            assertThat(adapter.current(CALLER)).containsExactlyInAnyOrder("ENF", "ENF_AUTO");
        }

        @Test
        void current_with_a_type_code_flagged_in_two_entries_should_hold_it_once() {
            answer(types(entry("ENF", "true"), entry("ENF", "true"), entry("ENF_AUTO", "true")));

            assertThat(adapter.current(CALLER)).containsExactlyInAnyOrder("ENF", "ENF_AUTO");
        }

        @Test
        void current_with_a_flagged_entry_with_no_type_code_should_leave_it_out() {
            answer(types(entry("ENF", "true"), "{\"typeCode\":\"  \",\"bulkResulting\":true}",
                    "{\"bulkResulting\":true}"));

            assertThat(adapter.current(CALLER)).containsExactly("ENF");
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"rotaBusinessTypes\":[]}", "{}", "{\"rotaBusinessTypes\":{}}", "[]", "\"x\"",
            "{\"rotaBusinessTypes\":[{\"typeCode\":\"ENF\",\"bulkResulting\":false},{\"typeCode\":\"REM\"}]}"})
        void current_with_no_entry_marked_as_bulk_resulting_should_fail_with_a_bad_response(final String body) {
            answer(body);

            assertFails(CpDependencyException.Kind.BAD_RESPONSE);
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "not json"})
        void current_with_an_empty_or_unreadable_body_should_fail_with_a_bad_response(final String body) {
            answer(body);

            assertFails(CpDependencyException.Kind.BAD_RESPONSE);
        }
    }

    @Nested
    @DisplayName("Failures")
    class Failures {

        @ParameterizedTest
        @ValueSource(ints = {401, 403})
        void current_refused_should_fail_access_denied(final int status) {
            answerStatus(status);

            assertFails(CpDependencyException.Kind.ACCESS_DENIED);
        }

        @ParameterizedTest
        @ValueSource(ints = {408, 429, 503, 504})
        void current_unavailable_after_the_retries_should_fail_unavailable(final int status) {
            answerStatus(status);

            assertFails(CpDependencyException.Kind.UNAVAILABLE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void current_with_the_connection_reset_should_fail_unavailable() {
            wireMock.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertFails(CpDependencyException.Kind.UNAVAILABLE);
        }

        @ParameterizedTest
        @ValueSource(ints = {404, 500, 502, 400})
        void current_failing_should_fail_with_a_bad_response(final int status) {
            answerStatus(status);

            assertFails(CpDependencyException.Kind.BAD_RESPONSE);
        }
    }

    @Nested
    @DisplayName("The request")
    class Request {

        @Test
        void current_for_a_user_should_be_read_as_the_user_with_the_bulk_filter_only_and_the_vendor_media_type() {
            answer(BULK_TYPES);

            adapter.current(CALLER);

            wireMock.verify(1, getRequestedFor(urlPathEqualTo(PATH))
                    .withQueryParam("bulkResulting", equalTo("true"))
                    .withQueryParam("jurisdiction", absent())
                    .withQueryParam("typeCode", absent())
                    .withHeader("Accept", equalTo(ACCEPT))
                    .withHeader("CJSCPPUID", equalTo(USER))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo("correlation-1")));
        }
    }

    @Nested
    @DisplayName("The hold")
    class TheHold {

        @Test
        void current_within_5_minutes_should_be_held_in_one_entry_shared_by_every_user() {
            answer(BULK_TYPES);

            adapter.current(CALLER);
            answer(types(entry("ENF", "true")));
            advance(Duration.ofMinutes(5).minusNanos(1));

            assertThat(adapter.current(OTHER_CALLER)).containsExactlyInAnyOrder("ENF", "ENF_AUTO");
            wireMock.verify(1, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void current_after_5_minutes_should_be_read_again() {
            answer(BULK_TYPES);
            adapter.current(CALLER);
            answer(types(entry("ENF", "true")));

            advance(Duration.ofMinutes(5));

            assertThat(adapter.current(OTHER_CALLER)).containsExactly("ENF");
            wireMock.verify(2, getRequestedFor(urlPathEqualTo(PATH)));
            wireMock.verify(1, getRequestedFor(urlPathEqualTo(PATH)).withHeader("CJSCPPUID", equalTo(OTHER_USER)));
        }

        @Test
        void current_refused_for_one_user_should_not_be_held_for_another() {
            answerStatus(403);
            assertFails(CpDependencyException.Kind.ACCESS_DENIED);

            answer(BULK_TYPES);

            assertThat(adapter.current(OTHER_CALLER)).containsExactlyInAnyOrder("ENF", "ENF_AUTO");
            wireMock.verify(2, getRequestedFor(urlPathEqualTo(PATH)));
            wireMock.verify(1, getRequestedFor(urlPathEqualTo(PATH)).withHeader("CJSCPPUID", equalTo(OTHER_USER)));
        }

        @Test
        void current_after_a_failure_should_not_hold_the_failure() {
            answerStatus(503);
            assertFails(CpDependencyException.Kind.UNAVAILABLE);
            answer(types(entry("REM", "false")));
            assertFails(CpDependencyException.Kind.BAD_RESPONSE);

            answer(BULK_TYPES);

            assertThat(adapter.current(CALLER)).containsExactlyInAnyOrder("ENF", "ENF_AUTO");
            wireMock.verify(ATTEMPTS + 2, getRequestedFor(urlPathEqualTo(PATH)));
        }
    }
}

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
import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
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
 * Reference data's reads for the submit, as 003 contracts/consumed-apis.md says: the organisation unit
 * of the batch's court centre (read 2). Values are synthetic.
 */
@DisplayName("Reference data's reads for the submit")
class ReferenceDataClientSubmitTest {

    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final String CORRELATION = "correlation-1";
    private static final CallerContext CALLER = new CallerContext(USER, Optional.of(CORRELATION));
    private static final int ATTEMPTS = 3;
    private static final UUID COURT_CENTRE = UUID.fromString("c0000000-0000-4000-8000-000000000001");

    private final WireMockServer wireMock = new WireMockServer(wireMockOptions());
    private ReferenceDataClient client;

    @BeforeEach
    void start() {
        wireMock.start();
        client = new ReferenceDataClient(new CpHttpClient(baseUrl(wireMock), Duration.ofSeconds(1),
                Duration.ofSeconds(2), ATTEMPTS, Duration.ofMillis(1), Duration.ofMillis(1), wait -> {
                }));
    }

    @AfterEach
    void stop() {
        wireMock.stop();
    }

    private static void assertFailure(final Supplier<?> read, final CpDependencyException.Kind kind) {
        assertThatThrownBy(read::get).isInstanceOfSatisfying(CpDependencyException.class, failure -> {
            assertThat(failure.getKind()).isEqualTo(kind);
            assertThat(failure.getDependency()).isEqualTo("referencedata");
        });
    }

    @Nested
    @DisplayName("Organisation unit by id (read 2)")
    class OrganisationUnit {

        private static final String PATH = "/referencedata-query-api/query/api/rest/referencedata/organisation-units/"
                + COURT_CENTRE;
        private static final String ACCEPT = "application/vnd.referencedata.query.organisation-unit+json";

        private MappingBuilder unit() {
            return get(urlPathEqualTo(PATH));
        }

        private Optional<String> read() {
            return client.ouCode(COURT_CENTRE, CALLER);
        }

        @Test
        void ouCode_should_be_read_as_the_submitter_with_the_exact_media_type_and_the_correlation_id() {
            wireMock.stubFor(unit().willReturn(okJson("{\"id\":\"" + COURT_CENTRE + "\",\"oucode\":\"B01ZZ00\","
                    + "\"oucodeL3Name\":\"Synthetic Magistrates' Court\"}")));

            assertThat(read()).contains("B01ZZ00");
            wireMock.verify(1, getRequestedFor(urlPathEqualTo(PATH))
                    .withHeader("Accept", equalTo(ACCEPT))
                    .withHeader("CJSCPPUID", equalTo(USER))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(CORRELATION)));
        }

        @Test
        void ouCode_for_a_unit_reference_data_does_not_hold_should_be_absent() {
            wireMock.stubFor(unit().willReturn(aResponse().withStatus(404)));

            assertThat(read()).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"id\":\"c0000000-0000-4000-8000-000000000001\"}", "{\"oucode\":null}"})
        void ouCode_absent_from_the_unit_should_be_absent(final String body) {
            wireMock.stubFor(unit().willReturn(okJson(body)));

            assertThat(read()).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"oucode\":\"   \"}", "{\"oucode\":\"\"}", "{\"oucode\":42}",
            "{\"oucode\":[\"B01ZZ00\"]}", "[{\"oucode\":\"B01ZZ00\"}]", "\"B01ZZ00\""})
        void ouCode_blank_or_not_a_string_or_a_body_that_is_not_an_object_should_fail(final String body) {
            wireMock.stubFor(unit().willReturn(okJson(body)));

            assertFailure(this::read, CpDependencyException.Kind.BAD_RESPONSE);
        }

        @ParameterizedTest
        @ValueSource(ints = {401, 403})
        void ouCode_refused_should_be_access_denied(final int status) {
            wireMock.stubFor(unit().willReturn(aResponse().withStatus(status)));

            assertFailure(this::read, CpDependencyException.Kind.ACCESS_DENIED);
            wireMock.verify(1, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @ParameterizedTest
        @ValueSource(ints = {408, 429, 503, 504})
        void ouCode_with_no_answer_after_the_retries_should_be_unavailable(final int status) {
            wireMock.stubFor(unit().willReturn(aResponse().withStatus(status)));

            assertFailure(this::read, CpDependencyException.Kind.UNAVAILABLE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void ouCode_with_a_reset_connection_after_the_retries_should_be_unavailable() {
            wireMock.stubFor(unit().willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertFailure(this::read, CpDependencyException.Kind.UNAVAILABLE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }

        @Test
        void ouCode_with_a_server_error_after_the_retries_should_fail() {
            wireMock.stubFor(unit().willReturn(aResponse().withStatus(500)));

            assertFailure(this::read, CpDependencyException.Kind.BAD_RESPONSE);
            wireMock.verify(ATTEMPTS, getRequestedFor(urlPathEqualTo(PATH)));
        }
    }
}

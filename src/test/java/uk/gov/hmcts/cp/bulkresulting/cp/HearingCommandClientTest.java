package uk.gov.hmcts.cp.bulkresulting.cp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import uk.gov.hmcts.cp.bulkresulting.pipeline.AttendanceCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CallResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SendWindow;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

class HearingCommandClientTest {

    private static final String PATH = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());
    private static final AttendanceCommand COMMAND = new AttendanceCommand(PipelineFixtures.SUBMITTER, "corr",
            PipelineFixtures.HEARING, PipelineFixtures.D1, PipelineFixtures.DAY, AttendanceType.IN_PERSON);
    private static final SendWindow OPEN = new SendWindow(System.nanoTime(), Duration.ofHours(1));

    @BeforeAll
    static void start() {
        WIREMOCK.start();
    }

    @AfterAll
    static void stop() {
        WIREMOCK.stop();
    }

    private static HearingCommandClient client(final String baseUrl, final Duration read) {
        return new HearingCommandClient(baseUrl, Duration.ofSeconds(2), read);
    }

    @ParameterizedTest
    @CsvSource({"202, Accepted", "401, Refused", "403, Refused", "408, Uncertain", "429, Uncertain",
        "500, Uncertain", "504, Uncertain", "302, Rejected", "400, Rejected", "404, Rejected", "409, Rejected",
        "415, Rejected"})
    void each_status_should_be_classified(final int status, final String kind) {
        WIREMOCK.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(status)));

        assertThat(client(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(5)).attendance(COMMAND, OPEN).getClass()
                .getSimpleName()).isEqualTo(kind);
    }

    @Test
    void a_reset_or_a_read_timeout_should_be_uncertain() {
        WIREMOCK.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        assertThat(client(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(5)).attendance(COMMAND, OPEN))
                .isInstanceOf(CallResult.Uncertain.class);

        WIREMOCK.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(202).withFixedDelay(1500)));
        assertThat(client(Loopback.baseUrl(WIREMOCK), Duration.ofMillis(200)).attendance(COMMAND, OPEN))
                .isEqualTo(new CallResult.Uncertain("failure=timeout"));
    }

    @Test
    void a_refused_connection_should_be_not_sent() throws IOException {
        final int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        assertThat(client(Loopback.baseUrl(closedPort), Duration.ofSeconds(5)).attendance(COMMAND, OPEN))
                .isEqualTo(new CallResult.NotSent("failure=connection-refused"));
        assertThat(UUID.fromString(PipelineFixtures.SUBMITTER.toString())).isNotNull();
    }
}

package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * SC-001 through {@code POST /batches}: a 100-hearing submit with a twelve-line template, every Common
 * Platform read answering after a fixed delay. Pins the call counts (one listing call per bulk business
 * type, one result definitions call, one notepad call per short code, one read per hearing) and that at
 * most 10 hearing reads and at most 10 notepad reads are under way at once
 * ({@code bulkresulting.cp.parallelism}), and that the {@code POST /batches} call alone is answered within
 * {@link #MAX_SUBMIT_MILLIS}. Hearing reads are delayed 100 ms each, so reading the 100 hearings one at a time
 * would take 10 s or more and fail that check. An untimed warm-up submit through the same context, refused
 * before the take, comes first, so the timed one does not measure a cold start. The 10-second p95 itself is
 * measured in performance testing.
 * The hearing and notepad reads are delayed, and counted, by a WireMock response transformer ({@link UnderWay}):
 * a read is counted from the start of its delay until the delay is over, before the answer is written. The
 * service holds its place among the reads it allows under way at once from before it sends a read until after
 * it has the answer, so the stub's count never exceeds what the service holds. Counting until WireMock's
 * {@code afterComplete}, which runs after the answer is written, over-counted on a slow runner: the service
 * could have the answer, free its place and start the next read before the count came down (12 for at most 10
 * seen on CI). Counting only inside the delay can under-count a read that has arrived but not yet started its
 * delay; at 100 ms a read, genuinely parallel reads still overlap, so the lower bound of 2 holds. The stub runs
 * on {@link #STUB_THREADS} threads so it never caps the count itself. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"bulkresulting.cp.initial-backoff=1ms", "bulkresulting.submit.enabled=true",
            "bulkresulting.search.max-batch-size=100", "bulkresulting.template-validation.mode=enforce",
            "bulkresulting.cp.parallelism=10"})
class SubmitTimingIT {

    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final String COURT = "11111111-1111-4111-8111-111111111111";
    private static final String DAY = "2026-12-01";
    private static final String OU_CODE = "B01ZZ00";
    private static final int HEARINGS = 100;
    private static final int SHORT_CODES = 12;
    private static final int PARALLELISM = 10;
    private static final int READ_DELAY_MILLIS = 100;
    private static final int OTHER_DELAY_MILLIS = 20;
    /** More stub threads than reads the service could send at once, so the stub never caps the count. */
    private static final int STUB_THREADS = 50;
    /**
     * Calibrated to the GitHub ubuntu runner, the slowest place this test runs: PR #37 CI run 51110066170 took
     * 1.5 s for this submit (22 Dec 2026). 5 s leaves room for a slow runner while still failing a submit that
     * reads hearings one at a time (10 s or more). Revisit from the CI value logged after the push.
     */
    private static final long MAX_SUBMIT_MILLIS = 5_000;
    private static final Logger LOG = LoggerFactory.getLogger(SubmitTimingIT.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String PROFILE = "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user";
    private static final String HEARING_PATH = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String UNIT_PATH = "/referencedata-query-api/query/api/rest/referencedata/organisation-units/";
    private static final String LISTING_PATH = "/listing-query-api/query/api/rest/listing/hearings/range-search";
    private static final String DEFINITIONS_PATH =
            "/referencedata-query-api/query/api/rest/referencedata/result-definitions";
    private static final String NOTEPAD_PATH = "/referencedata-query-api/query/api/rest/referencedata/definition";

    private static final UnderWay HEARING_READS = new UnderWay("hearing-reads");
    private static final UnderWay NOTEPAD_READS = new UnderWay("notepad-reads");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock").containerThreads(STUB_THREADS)
            .extensions(HEARING_READS, NOTEPAD_READS));

    @LocalServerPort
    private int port;

    private final HttpClient http = HttpClient.newHttpClient();

    /**
     * Answers the reads of one kind after the read delay, counting those inside that delay now and the most
     * there have been at once. The count goes up when the stub starts a read's delay and down when the delay
     * is over, before WireMock writes the answer, so a read is counted only while the service is still waiting
     * for it, holding its place among the reads it allows under way at once.
     */
    static final class UnderWay implements ResponseDefinitionTransformerV2 {

        private final String name;
        private final AtomicInteger now = new AtomicInteger();
        private final AtomicInteger peak = new AtomicInteger();

        UnderWay(final String name) {
            this.name = name;
        }

        @Override
        public ResponseDefinition transform(final ServeEvent serveEvent) {
            peak.accumulateAndGet(now.incrementAndGet(), Math::max);
            try {
                Thread.sleep(READ_DELAY_MILLIS);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("The delayed read was interrupted", interrupted);
            } finally {
                now.decrementAndGet();
            }
            return serveEvent.getResponseDefinition();
        }

        @Override
        public boolean applyGlobally() {
            return false;
        }

        @Override
        public String getName() {
            return name;
        }

        int highest() {
            return peak.get();
        }

        /** Forgets the highest count so far, leaving the reads under way counted. */
        void resetHighest() {
            peak.set(0);
        }
    }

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

    private static UUID hearing(final int n) {
        return UUID.fromString("aaaaaaaa-0000-4000-8000-%012d".formatted(n));
    }

    private static UUID definition(final int n) {
        return UUID.fromString("22222222-2222-4222-8222-%012d".formatted(n));
    }

    private static String shortCode(final int n) {
        return "TA%02d".formatted(n);
    }

    private static void stubEveryRead() {
        WIREMOCK.stubFor(get(urlPathEqualTo(PROFILE)).atPriority(1).willReturn(okJson("""
                {"userId": "%s", "firstName": "Ada", "lastName": "Clerk"}""".formatted(USER))
                .withFixedDelay(OTHER_DELAY_MILLIS)));
        WIREMOCK.stubFor(get(urlPathEqualTo(UNIT_PATH + COURT)).atPriority(1).willReturn(okJson("""
                {"id": "%s", "oucode": "%s"}""".formatted(COURT, OU_CODE)).withFixedDelay(OTHER_DELAY_MILLIS)));
        final String listed = String.join(",", IntStream.rangeClosed(1, HEARINGS)
                .mapToObj(n -> "{\"id\": \"" + hearing(n) + "\", \"hearingDays\": []}").toList());
        WIREMOCK.stubFor(get(urlPathEqualTo(LISTING_PATH)).atPriority(1)
                .withQueryParam("businessType", equalTo("ENF"))
                .willReturn(okJson("{\"results\": %d, \"pageCount\": 1, \"hearings\": [%s]}".formatted(HEARINGS, listed))
                        .withFixedDelay(OTHER_DELAY_MILLIS)));
        WIREMOCK.stubFor(get(urlPathEqualTo(LISTING_PATH)).atPriority(1)
                .withQueryParam("businessType", equalTo("ENF_AUTO"))
                .willReturn(okJson("{\"results\": 0, \"pageCount\": 1, \"hearings\": []}")
                        .withFixedDelay(OTHER_DELAY_MILLIS)));
        for (int n = 1; n <= HEARINGS; n++) {
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(n))).atPriority(1).willReturn(okJson("""
                    {"hearing": {"id": "%s", "courtCentre": {"id": "%s"},
                      "hearingDays": [{"sittingDay": "%sT10:00:00.000Z"}],
                      "prosecutionCases": [{"id": "%s", "defendants": [{"id": "%s"}]}]}}"""
                    .formatted(hearing(n), COURT, DAY, UUID.randomUUID(), UUID.randomUUID()))
                    .withTransformers(HEARING_READS.getName())));
        }
        final String definitions = String.join(",", IntStream.rangeClosed(1, SHORT_CODES).mapToObj(n -> """
                {"id": "%s", "shortCode": "%s", "label": "Synthetic result %d", "level": "O", "category": "F",
                 "financial": "N", "resultDefinitionGroup": "BulkResulting"}"""
                .formatted(definition(n), shortCode(n), n)).toList());
        WIREMOCK.stubFor(get(urlPathEqualTo(DEFINITIONS_PATH)).atPriority(1)
                .willReturn(okJson("{\"resultDefinitions\": [" + definitions + "]}").withFixedDelay(OTHER_DELAY_MILLIS)));
        for (int n = 1; n <= SHORT_CODES; n++) {
            WIREMOCK.stubFor(get(urlPathEqualTo(NOTEPAD_PATH)).atPriority(1)
                    .withQueryParam("originalText", equalTo(shortCode(n))).willReturn(okJson("""
                            {"resultDefinitionId": "%s", "promptChoices": [], "childResultDefinitions": []}"""
                            .formatted(definition(n))).withTransformers(NOTEPAD_READS.getName())));
        }
    }

    private static String body(final UUID bulkId) {
        return body(bulkId, shortCode(1));
    }

    /** The submit's body, its first line sent under {@code firstShortCode}. */
    private static String body(final UUID bulkId, final String firstShortCode) {
        final String ids = String.join(",", IntStream.rangeClosed(1, HEARINGS)
                .mapToObj(n -> "\"" + hearing(n) + "\"").toList());
        final String lines = String.join(",", IntStream.rangeClosed(1, SHORT_CODES).mapToObj(n -> """
                {"lineId": "44444444-4444-4444-8444-%012d", "childLineIds": [], "resultDefinitionId": "%s",
                 "shortCode": "%s", "resultLabel": "Synthetic result %d", "level": "OFFENCE", "category": "F",
                 "prompts": []}""".formatted(n, definition(n), n == 1 ? firstShortCode : shortCode(n), n)).toList());
        return """
                {"bulkId": "%s", "courtCentreId": "%s", "hearingDate": "%s", "hearingIds": [%s],
                 "template": [%s], "attendanceType": "IN_PERSON"}""".formatted(bulkId, COURT, DAY, ids, lines);
    }

    private HttpRequest post(final String body) {
        return HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting/batches"))
                .header("CJSCPPUID", USER)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    /**
     * An untimed submit through the same context first, so the timed one does not measure a cold start: the
     * same 100 hearings, its first line sent as {@code AECB}, so it runs the reads up to read 1 and is answered
     * 400 {@code AECB_NOT_SUPPORTED} without taking a hearing. The request log and the highest counts are then
     * reset, so the call-count and in-flight assertions see the timed submit alone.
     */
    private void warmUp() throws Exception {
        final long started = System.nanoTime();
        final HttpResponse<String> warmUp = http.send(post(body(UUID.randomUUID(), "AECB")),
                HttpResponse.BodyHandlers.ofString());
        LOG.info("SubmitTimingIT warm_up_ms={}", (System.nanoTime() - started) / 1_000_000);
        assertThat(warmUp.statusCode()).as(warmUp.body()).isEqualTo(400);
        assertThat(MAPPER.readTree(warmUp.body()).get("code").asString()).isEqualTo("AECB_NOT_SUPPORTED");
        WIREMOCK.resetRequests();
        HEARING_READS.resetHighest();
        NOTEPAD_READS.resetHighest();
    }

    @Test
    void a_100_hearing_submit_should_read_each_dependency_once_and_at_most_10_reads_of_a_kind_at_once()
            throws Exception {
        stubEveryRead();
        warmUp();
        final UUID bulkId = UUID.randomUUID();
        final HttpRequest submit = post(body(bulkId));

        final long started = System.nanoTime();
        final HttpResponse<String> response = http.send(submit, HttpResponse.BodyHandlers.ofString());
        final long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
        LOG.info("SubmitTimingIT elapsed_ms={} hearing_reads_peak={} notepad_reads_peak={}", elapsedMillis,
                HEARING_READS.highest(), NOTEPAD_READS.highest());

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(elapsedMillis).as("POST /batches elapsed ms").isLessThan(MAX_SUBMIT_MILLIS);
        final JsonNode answer = MAPPER.readTree(response.body());
        assertThat(answer.get("takenCount").asInt()).isEqualTo(HEARINGS);
        for (final String businessType : List.of("ENF", "ENF_AUTO")) {
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(LISTING_PATH))
                    .withQueryParam("businessType", equalTo(businessType)));
        }
        WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(DEFINITIONS_PATH)));
        for (int n = 1; n <= SHORT_CODES; n++) {
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(NOTEPAD_PATH))
                    .withQueryParam("originalText", equalTo(shortCode(n))));
        }
        WIREMOCK.verify(SHORT_CODES, getRequestedFor(urlPathEqualTo(NOTEPAD_PATH)));
        WIREMOCK.verify(HEARINGS, getRequestedFor(urlPathMatching(HEARING_PATH + ".*")));
        assertThat(HEARING_READS.highest()).as("hearing reads under way at once").isBetween(2, PARALLELISM);
        assertThat(NOTEPAD_READS.highest()).as("notepad reads under way at once").isBetween(2, PARALLELISM);
    }
}

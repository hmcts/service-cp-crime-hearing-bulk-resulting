package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.config.PipelineProperties;
import uk.gov.hmcts.cp.bulkresulting.cp.NotepadDefinitionsClient;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ResultDefinitions;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 004 User Story 5 scenario 3 and SC-005: hearing refusing connections for 10 and for 20 minutes,
 * through the poller, the worker, the write guard and PostgreSQL with the service's own settings
 * (back-off 5, 10, 20, 40 s then every 2 min; a 15-minute budget per step). Hearing is a WireMock
 * server on a fixed loopback port, stopped for the outage (every connection refused before any byte,
 * so each command is shown not sent) and started again at its end. The outage is hearing's only:
 * reference data's notepad parse is served by its own WireMock server (the save's
 * {@code ResultDefinitions} bound to it), which keeps answering, so the save is built, recorded as sent,
 * refused, rolled back and retried like the other commands. One more run has reference data down
 * with hearing for the 10 minutes, so the save backs off from READ on its read.
 *
 * <p>The test clock: the back-off, the budget and the claim are all judged on the database's clock,
 * which a test cannot move, so the suite moves the rows instead. Advancing the test clock by a
 * duration moves every row's {@code next_attempt_at} and {@code step_started_at} that far into the
 * past, which the claim, the budget and the back-off read exactly as that much more database time.
 * Between polls no claim is held. The clock reads the durations advanced plus the real time gone by.</p>
 *
 * <p>Four hearings of one batch: one sends its share, one its first attendance and one its save from
 * the start; the fourth's share first comes due 8 minutes in, so its budget runs to 23 minutes. The
 * notepad answer is held for the batch (on a time source the suite moves on between runs), so with
 * reference data up it is read once. Every fixture is synthetic.</p>
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.pipeline.dispatch=unguarded", "bulkresulting.pipeline.poll-interval=1h"})
class OutageIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static final int PORT = freePort();
    private static final int REFERENCE_DATA_PORT = freePort();
    private static final ControlledTicker HOLD_TIME = new ControlledTicker();
    private static final String COMMANDS_PATH = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final UUID SHARES = UUID.fromString("a0000000-0000-4000-8000-0000000000a1");
    private static final UUID ATTENDS = UUID.fromString("a0000000-0000-4000-8000-0000000000a2");
    private static final UUID SHARES_LATER = UUID.fromString("a0000000-0000-4000-8000-0000000000a3");
    private static final UUID SAVES = UUID.fromString("a0000000-0000-4000-8000-0000000000a4");
    private static final Duration LATER = Duration.ofMinutes(8);
    private static final Duration STEP_OVER = Duration.ofMillis(50);
    private static final Duration RESUMES_WITHIN = Duration.ofMinutes(2);
    private static final int MOST_POLLS = 400;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PipelinePoller poller;

    private final WireMockServer hearing = new WireMockServer(Loopback.wireMockOptions().port(PORT));
    private final WireMockServer referenceData = new WireMockServer(
            Loopback.wireMockOptions().port(REFERENCE_DATA_PORT));

    /** The save's reference data reads, on reference data's own server and a hold the suite moves on. */
    @TestConfiguration(proxyBeanMethods = false)
    static class ReferenceDataServer {

        @Bean
        @Primary
        ResultDefinitions referenceDataOnItsOwnServer(final PipelineProperties pipeline) {
            return new NotepadDefinitionsClient(Loopback.baseUrl(REFERENCE_DATA_PORT), pipeline.connectTimeout(),
                    pipeline.readTimeout(), new NoOpCallObserver(), pipeline.backoffBudget(), HOLD_TIME, 10);
        }
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        } catch (final IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    @DynamicPropertySource
    static void cpBaseUrl(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> Loopback.baseUrl(PORT));
    }

    @BeforeEach
    void seed() {
        // Each run's batch has the same id: the notepad answer held for the last run is let go.
        HOLD_TIME.advance(Duration.ofHours(1));
        if (referenceData.isRunning()) {
            referenceData.stop();
        }
        startReferenceData();
        PipelineRows.clear(jdbc);
        PipelineRows.batch(jdbc, "NOT_PRESENT");
        final String confirmed = "recheck_passed_at = now(), confirmed_defendant_ids = ARRAY['" + PipelineRows.D1
                + "', '" + PipelineRows.D2 + "']::uuid[]";
        PipelineRows.row(jdbc, SHARES, "IN_PROGRESS", "ATTENDANCE_SENT", confirmed);
        PipelineRows.row(jdbc, ATTENDS, "IN_PROGRESS", "DRAFT_SAVED", "recheck_passed_at = now()");
        PipelineRows.row(jdbc, SAVES, "IN_PROGRESS", "READ", "recheck_passed_at = now()");
        PipelineRows.row(jdbc, SHARES_LATER, "IN_PROGRESS", "ATTENDANCE_SENT", confirmed
                + ", next_attempt_at = now() + interval '" + LATER.toSeconds() + " seconds'");
    }

    @AfterEach
    void stopServers() {
        for (final WireMockServer server : List.of(hearing, referenceData)) {
            if (server.isRunning()) {
                server.stop();
            }
        }
    }

    private void startHearing() {
        hearing.start();
        hearing.stubFor(post(urlPathMatching(COMMANDS_PATH + "(/.*)?")).willReturn(aResponse().withStatus(202)));
    }

    /** Starts reference data's server when it is down, keeping the journal of a server already up. */
    private void startReferenceData() {
        if (!referenceData.isRunning()) {
            referenceData.start();
            referenceData.stubFor(get(urlPathEqualTo(PipelineRows.DEFINITIONS_PATH))
                    .willReturn(okJson(PipelineRows.DEFINITIONS)));
        }
    }

    /** The hearings whose command reached hearing, by the hearing id in the command's correlation id. */
    private List<UUID> reachedHearing() {
        return hearing.isRunning() ? hearing.findAll(postRequestedFor(urlPathMatching(COMMANDS_PATH + "(/.*)?")))
                .stream().map(request -> UUID.fromString(request.getHeader("CPPCLIENTCORRELATIONID").split(":")[1]))
                .toList() : List.of();
    }

    private Map<UUID, Map<String, Object>> rows() {
        final Map<UUID, Map<String, Object>> rows = new HashMap<>();
        for (final UUID each : List.of(SHARES, ATTENDS, SAVES, SHARES_LATER)) {
            rows.put(each, PipelineRows.read(jdbc, each));
        }
        return rows;
    }

    /** The time until the next due row, on the database's clock, or null when no row is due again. */
    private Duration untilNextDue() {
        final Double seconds = jdbc.sql("""
                        SELECT GREATEST(0, min(EXTRACT(EPOCH FROM next_attempt_at - now())))
                        FROM bulk_resulting_hearing WHERE status IN ('PENDING', 'IN_PROGRESS')""")
                .query(Double.class).single();
        return seconds == null ? null : Duration.ofMillis(Math.round(seconds * 1000));
    }

    /** The test clock (see the class comment). */
    private final class OutageClock {

        private final long started = System.nanoTime();
        private Duration advanced = Duration.ZERO;

        Duration now() {
            return advanced.plusNanos(System.nanoTime() - started);
        }

        void advance(final Duration by) {
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing
                               SET next_attempt_at = next_attempt_at - :ms * interval '1 millisecond',
                                   step_started_at = step_started_at - :ms * interval '1 millisecond'""")
                    .param("ms", by.toMillis()).update();
            advanced = advanced.plus(by);
        }
    }

    /** What the outage run saw, on the test clock. */
    private static final class Timeline {

        private final Map<UUID, List<Duration>> triesAt = new LinkedHashMap<>();
        private final Map<UUID, Duration> reachedAt = new HashMap<>();
        private final Map<UUID, Duration> settledAt = new HashMap<>();
        private final Map<UUID, Integer> attempts = new HashMap<>();
        private final Map<UUID, List<String>> detailsSeen = new HashMap<>();
        private Duration recoveredAt;

        /**
         * Records, after a poll, each new try (its attempts count rose), each settled row and each
         * command that reached hearing.
         */
        void observe(final Duration now, final Map<UUID, Map<String, Object>> rows, final List<UUID> reachedNow) {
            rows.forEach((hearingId, row) -> {
                final int tried = ((Number) row.get("attempts")).intValue();
                if (tried > attempts.getOrDefault(hearingId, 0)) {
                    triesAt.computeIfAbsent(hearingId, first -> new ArrayList<>()).add(now);
                    detailsSeen.computeIfAbsent(hearingId, first -> new ArrayList<>())
                            .add(String.valueOf(row.get("failure_detail")));
                }
                attempts.put(hearingId, tried);
                if (!List.of("PENDING", "IN_PROGRESS").contains(row.get("status"))) {
                    settledAt.putIfAbsent(hearingId, now);
                }
            });
            reachedNow.forEach(hearingId -> reachedAt.putIfAbsent(hearingId, now));
        }

        Duration recovered() {
            return recoveredAt;
        }

        Map<UUID, List<Duration>> tries() {
            return triesAt;
        }

        Map<UUID, Duration> reached() {
            return reachedAt;
        }

        Map<UUID, Duration> settled() {
            return settledAt;
        }

        /** Why each of one hearing's tries failed, in order. */
        List<String> details(final UUID hearingId) {
            return detailsSeen.getOrDefault(hearingId, List.of());
        }

        /** The gaps between one hearing's tries. */
        List<Duration> gaps(final UUID hearingId) {
            final List<Duration> at = triesAt.get(hearingId);
            final List<Duration> gaps = new ArrayList<>();
            for (int each = 1; each < at.size(); each++) {
                gaps.add(at.get(each).minus(at.get(each - 1)));
            }
            return gaps;
        }
    }

    /**
     * Runs the pipeline through an outage of the given length from now: polls whenever a row is due,
     * advancing the test clock to the next due time (never past the outage's end), until the run's
     * end condition holds.
     */
    private Timeline outage(final Duration length, final Predicate<Timeline> ended) {
        final OutageClock clock = new OutageClock();
        final Timeline timeline = new Timeline();
        for (int poll = 0; poll < MOST_POLLS && !ended.test(timeline); poll++) {
            if (!hearing.isRunning() && clock.now().compareTo(length) >= 0) {
                startHearing();
                startReferenceData();
                timeline.recoveredAt = clock.now();
            }
            poller.poll();
            timeline.observe(clock.now(), rows(), reachedHearing());
            final Duration next = untilNextDue();
            if (next != null && !ended.test(timeline)) {
                final Duration toRecovery = length.minus(clock.now());
                clock.advance((!hearing.isRunning() && toRecovery.compareTo(next) < 0 ? toRecovery : next)
                        .plus(STEP_OVER));
            }
        }
        assertThat(ended.test(timeline)).as("the run reached its end within %s polls", MOST_POLLS).isTrue();
        return timeline;
    }

    private static void assertRetriedOnTheBackoff(final Timeline timeline, final UUID hearingId) {
        final List<Duration> gaps = timeline.gaps(hearingId);
        assertThat(gaps).as("retried at 5, 10, 20 and 40 s, then every 2 minutes").hasSizeGreaterThan(5);
        final List<Duration> expected = List.of(Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(20),
                Duration.ofSeconds(40), Duration.ofMinutes(2), Duration.ofMinutes(2));
        for (int each = 0; each < expected.size(); each++) {
            assertThat(gaps.get(each).toMillis()).as("gap %s", each + 1)
                    .isCloseTo(expected.get(each).toMillis(), within(1000L));
        }
    }

    private int notepadReads() {
        return referenceData.findAll(getRequestedFor(urlPathEqualTo(PipelineRows.DEFINITIONS_PATH))).size();
    }

    @Test
    void a_10_minute_outage_should_fail_no_hearing_and_the_batch_should_resume_within_2_minutes_of_recovery() {
        final Timeline timeline = outage(Duration.ofMinutes(10), seen -> seen.reached().size() == 4);

        assertThat(timeline.details(SAVES)).as("each try built the save, sent it and found it refused, not sent")
                .hasSizeGreaterThan(5)
                .allSatisfy(detail -> assertThat(detail).isEqualTo("step=save;dependency=hearing;"
                        + "failure=connection-refused"));
        assertThat(notepadReads()).as("reference data read once for the batch, its answer held").isEqualTo(1);
        assertThat(timeline.settled()).as("no hearing failed").isEmpty();
        assertRetriedOnTheBackoff(timeline, SHARES);
        assertRetriedOnTheBackoff(timeline, ATTENDS);
        assertRetriedOnTheBackoff(timeline, SAVES);
        assertThat(timeline.reached()).allSatisfy((hearingId, at) -> assertThat(at)
                .as("sent within 2 minutes of hearing's return").isBetween(timeline.recovered(),
                        timeline.recovered().plus(RESUMES_WITHIN)));
        final Map<UUID, Map<String, Object>> rows = rows();
        assertThat(rows.get(SHARES)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "SHARE_SENT");
        assertThat(rows.get(ATTENDS)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "ATTENDANCE_SENT");
        assertThat(rows.get(SAVES)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "DRAFT_SENT");
        assertThat(rows.get(SHARES_LATER)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "SHARE_SENT");
    }

    @Test
    void a_20_minute_outage_should_fail_each_slot_holder_15_to_17_minutes_after_its_step_started_and_the_rest_continue() {
        final Timeline timeline = outage(Duration.ofMinutes(20), seen -> seen.settled().size() == 3
                && seen.reached().containsKey(SHARES_LATER));

        final Map<UUID, Map<String, Object>> rows = rows();
        for (final UUID failed : List.of(SHARES, ATTENDS, SAVES)) {
            assertThat(rows.get(failed)).containsEntry("status", "TECHNICAL_FAILURE")
                    .containsEntry("failure_code", "DEPENDENCY_UNAVAILABLE").containsEntry("inflight_slot", null);
            final Duration stepStarted = timeline.tries().get(failed).getFirst();
            assertThat(timeline.settled().get(failed).minus(stepStarted)).as("failed 15 to 17 minutes after its step started")
                    .isBetween(Duration.ofMinutes(15), Duration.ofMinutes(17));
            assertThat(timeline.reached()).doesNotContainKey(failed);
        }
        assertThat(timeline.reached().get(SHARES_LATER)).as("the rest of the batch continues once hearing returns")
                .isBetween(timeline.recovered(), timeline.recovered().plus(RESUMES_WITHIN));
        assertThat(rows.get(SHARES_LATER)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "SHARE_SENT");
        assertThat(timeline.tries().get(SHARES_LATER).getFirst()).as("its step started 8 minutes in")
                .isBetween(LATER, LATER.plusSeconds(5));
        assertThat(timeline.details(SAVES)).as("the save failed on hearing, never on reference data")
                .allSatisfy(detail -> assertThat(detail).doesNotContain("referencedata"));
    }

    @Test
    void a_10_minute_outage_of_hearing_and_reference_data_should_back_the_save_off_from_read_and_fail_no_hearing() {
        referenceData.stop();

        final Timeline timeline = outage(Duration.ofMinutes(10), seen -> seen.reached().size() == 4);

        assertThat(timeline.settled()).as("no hearing failed").isEmpty();
        assertRetriedOnTheBackoff(timeline, SAVES);
        assertThat(timeline.details(SAVES)).as("the save backed off on its reference data read")
                .allSatisfy(detail -> assertThat(detail).isEqualTo("step=save;dependency=referencedata;"
                        + "failure=connection-refused"));
        assertThat(timeline.reached()).allSatisfy((hearingId, at) -> assertThat(at)
                .as("sent within 2 minutes of the return").isBetween(timeline.recovered(),
                        timeline.recovered().plus(RESUMES_WITHIN)));
        assertThat(rows().get(SAVES)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "DRAFT_SENT");
    }
}

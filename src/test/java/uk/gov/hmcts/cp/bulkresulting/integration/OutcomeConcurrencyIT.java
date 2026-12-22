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
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D1;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D2;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.DAY;

import com.github.benmanes.caffeine.cache.Ticker;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcBatches;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcDraftOwners;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcHearingRows;
import uk.gov.hmcts.cp.bulkresulting.batch.OutcomeRollup;
import uk.gov.hmcts.cp.bulkresulting.cp.HearingCommandClient;
import uk.gov.hmcts.cp.bulkresulting.cp.NotepadDefinitionsClient;
import uk.gov.hmcts.cp.bulkresulting.events.Decision;
import uk.gov.hmcts.cp.bulkresulting.events.EventIntake;
import uk.gov.hmcts.cp.bulkresulting.events.HearingRowState;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEvent;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEventKey;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeEventApplier;
import uk.gov.hmcts.cp.bulkresulting.events.SharedReadClaim;
import uk.gov.hmcts.cp.bulkresulting.events.jms.EnvelopeReader;
import uk.gov.hmcts.cp.bulkresulting.events.persistence.JdbcIntakeLookup;
import uk.gov.hmcts.cp.bulkresulting.events.persistence.JdbcOutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpOutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpTerminationPoints;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Backoff;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PermissionSweep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineWorker;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.UnreachableUnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitDecision;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingQueries;
import uk.gov.hmcts.cp.bulkresulting.support.DirectIntake;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 005 with 004's workers (plan.md, Test approach: US4 sc 5 and test 35, US3 sc 4, US1 sc 6, SC-008):
 * hearing's commands stubbed by WireMock, the outcomes applied through the service's intake as the
 * subscription would take them, and the rows moved as 006 writes them (004's row contract), with SQL
 * and 004's public lock and roll-up entry ({@code OutcomeRollup}) in 006's lock order; no 006 code. Each "instance" is a row store and worker of its own over the one database, as in
 * {@code FaultIT}. A worker is paused before or after 004's pre-send check by the suite's row store,
 * which holds it on a latch until the test releases it. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.events.enabled=true", "spring.artemis.mode=embedded",
    "bulkresulting.events.sweep-interval=1h", "bulkresulting.pipeline.poll-interval=1h"})
class OutcomeConcurrencyIT {

    private static final String ATTENDANCE = "public.hearing.defendant-attendance-updated";
    private static final String SAVED = "public.hearing.draft-result-saved";
    private static final String SUCCESS = "public.events.hearing.hearing-resulted-success";
    private static final String MANAGE = "public.hearing.manage-results-failed";
    private static final String COMMANDS_PATH = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final String STATUS = "status";
    private static final String SHARE = "share";
    private static final String SUCCEEDED = "success";
    private static final String ROW_VERSION = "row_version";
    private static final Duration CONNECT = Duration.ofMillis(500);
    private static final Duration READ = Duration.ofSeconds(2);
    private static final Duration RESERVE = Duration.ofSeconds(1);
    private static final Duration IDLE = Duration.ofMillis(500);
    private static final Duration DEADLINE = Duration.ofSeconds(60);
    private static final Duration CLAIM_LENGTH = Duration.ofMinutes(2);
    private static final Duration SEND_WINDOW = Duration.ofSeconds(5);
    private static final Duration EVENT_WAIT = Duration.ofSeconds(60);
    private static final Duration PATIENCE = Duration.ofSeconds(30);
    private static final Backoff BACKOFF = new Backoff(List.of(Duration.ofSeconds(5), Duration.ofSeconds(10),
            Duration.ofSeconds(20), Duration.ofSeconds(40)), Duration.ofMinutes(2), Duration.ofMinutes(15));
    /** 004's default: an expired wait waits again. */
    private static final ExpiredWaitRule WAIT = (step, id, marker) -> ExpiredWaitDecision.WAIT;
    /** An attendance repeated once, as 006's rule does: REPEAT while the id's repeat is unused, then WAIT. */
    private static final ExpiredWaitRule ONE_REPEAT = (step, id, marker) -> marker == null
            ? ExpiredWaitDecision.REPEAT : ExpiredWaitDecision.WAIT;

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());

    /**
     * The test's own threads, one per task: each loop runs until the test is done, so the shared common pool,
     * one thread on a two-core runner, would run only the first of them.
     */
    private final ExecutorService threads = Executors.newCachedThreadPool();

    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private ReadStep readStep;
    @Autowired
    private ApplicationContext context;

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
        registry.add("bulkresulting.cp.base-url", () -> Loopback.baseUrl(WIREMOCK));
    }

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
        WIREMOCK.stubFor(post(urlPathMatching(COMMANDS_PATH + "(/.*)?")).willReturn(aResponse().withStatus(202)));
        PipelineRows.clear(jdbc);
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
        PipelineRows.batch(jdbc, "NOT_PRESENT");
    }

    // ---------------------------------------------------------------- instances

    /**
     * One instance's row store, with the suite's pause: held on a latch just before or just after 004's
     * pre-send check (the last read before the call) until the test releases it.
     */
    private final class PausingRows extends JdbcHearingRows {

        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private volatile Pause pause = Pause.NONE;

        PausingRows() {
            super(jdbc, new TransactionTemplate(transactionManager), new JdbcHearingRows.Settings(CLAIM_LENGTH,
                    DEADLINE, Duration.ofMinutes(15), RESERVE, IDLE, 10), new NoOpPipelineObserver(), new JdbcDraftOwners(jdbc));
        }

        PausingRows pausing(final Pause where) {
            pause = where;
            return this;
        }

        @Override
        public boolean mayStillSend(final PipelineRow row, final int version, final boolean retry,
                                    final Duration timeLeftNeeded) {
            if (pause == Pause.BEFORE_THE_CHECK) {
                hold();
            }
            final boolean may = super.mayStillSend(row, version, retry, timeLeftNeeded);
            if (pause == Pause.AFTER_THE_CHECK) {
                hold();
            }
            return may;
        }

        private void hold() {
            pause = Pause.NONE;
            reached.countDown();
            try {
                if (!released.await(PATIENCE.toSeconds(), TimeUnit.SECONDS)) {
                    throw new IllegalStateException("The paused worker was never released");
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("The paused worker was interrupted", interrupted);
            }
        }

        boolean awaitPaused() throws InterruptedException {
            return reached.await(PATIENCE.toSeconds(), TimeUnit.SECONDS);
        }

        void release() {
            released.countDown();
        }
    }

    /** Where a worker is held. */
    private enum Pause {
        NONE, BEFORE_THE_CHECK, AFTER_THE_CHECK
    }

    private PipelineWorker worker(final JdbcHearingRows rows, final ExpiredWaitRule rule) {
        final NotepadDefinitionsClient definitions = new NotepadDefinitionsClient(Loopback.baseUrl(WIREMOCK),
                CONNECT, READ, new NoOpCallObserver(), BACKOFF.budget(), Ticker.systemTicker(), 10);
        final PipelineWorker.Settings settings = new PipelineWorker.Settings(EVENT_WAIT, SEND_WINDOW,
                CONNECT.plus(READ), RESERVE, IDLE, BACKOFF);
        return new PipelineWorker(rows, new HearingCommandClient(Loopback.baseUrl(WIREMOCK), CONNECT, READ),
                new JdbcBatches(jdbc), definitions, readStep, new PermissionSweep(rows), rule,
                new UnreachableUnconfirmedMove(), settings, new NoOpPipelineObserver(), Clock.systemUTC());
    }

    /** One claim and run of the rows due, as one poll of an instance: how many rows it ran. */
    private int poll(final JdbcHearingRows rows, final PipelineWorker worker, final String owner) {
        final List<PipelineRow> claimed = rows.claim(owner, 3, Set.of(BULK));
        claimed.forEach(worker::run);
        return claimed.size();
    }

    /** A worker's run of one row, on its own thread, held where its row store pauses. */
    private CompletableFuture<Void> runAside(final PausingRows rows, final ExpiredWaitRule rule) {
        final List<PipelineRow> claimed = rows.claim("paused-instance", 1, Set.of(BULK));
        assertThat(claimed).hasSize(1);
        final PipelineWorker worker = worker(rows, rule);
        return CompletableFuture.runAsync(() -> worker.run(claimed.getFirst()), threads);
    }

    // ---------------------------------------------------------------- outcomes and rows

    /** Takes an event as the subscription would: through the service's intake, applied on this thread. */
    private boolean deliver(final UUID eventId, final String name, final String correlation, final String payload) {
        return DirectIntake.of(context).accept(EnvelopeReader.read(envelope(eventId, name, correlation, payload)));
    }

    private static String envelope(final UUID eventId, final String name, final String correlation,
                                   final String payload) {
        return """
                {"_metadata": {"id": "%s", "name": "%s", "correlation": {"client": "%s"}}%s}"""
                .formatted(eventId, name, correlation, payload);
    }

    private static String attendancePayload(final UUID hearing, final UUID defendant) {
        return ", \"hearingId\": \"%s\", \"defendantId\": \"%s\", \"attendanceDay\": {\"day\": \"%s\"}"
                .formatted(hearing, defendant, DAY);
    }

    private static String hearingPayload(final UUID hearing) {
        return ", \"hearingId\": \"%s\"".formatted(hearing);
    }

    private static String state207(final UUID hearing) {
        return (", \"hearingId\": \"%s\", \"error\": {\"type\": \"STATE\", \"code\": \"207\", "
                + "\"reason\": \"Synthetic free text\"}, \"info\": {\"hearingDay\": \"%s\"}").formatted(hearing, DAY);
    }

    private static String attendanceId(final UUID hearing, final int attempt, final UUID defendant) {
        return BULK + ":" + hearing + ":" + DAY + ":" + attempt + ":att:" + defendant;
    }

    private static String shareId(final UUID hearing, final int attempt) {
        return BULK + ":" + hearing + ":" + DAY + ":" + attempt + ":share";
    }

    private Map<String, Object> row(final UUID hearing) {
        return PipelineRows.read(jdbc, hearing);
    }

    private int version(final UUID hearing) {
        return (Integer) row(hearing).get(ROW_VERSION);
    }

    private void holdSlot(final UUID hearing, final int slot) {
        jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :s")
                .param("b", BULK).param("h", hearing).param("s", slot).update();
        jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :s WHERE hearing_id = :h").param("s", slot)
                .param("h", hearing).update();
    }

    private int slotsHeld() {
        return jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                .single();
    }

    private Map<String, Object> kept(final UUID eventId) {
        return jdbc.sql("SELECT state, reason, failure_count FROM bulk_event_inbox WHERE event_id = :e")
                .param("e", eventId).query().singleRow();
    }

    private String batch() {
        return jdbc.sql("SELECT status || ':' || hearing_count || ':' || done_count || ':' || failed_count "
                + "FROM bulk_resulting WHERE bulk_id = :b").param("b", BULK).query(String.class).single();
    }

    private static List<String> idsSent() {
        final List<LoggedRequest> sent = new ArrayList<>(
                WIREMOCK.findAll(postRequestedFor(urlPathMatching(COMMANDS_PATH + "(/.*)?"))));
        sent.sort(Comparator.comparing(LoggedRequest::getLoggedDate));
        return sent.stream().map(request -> request.getHeader("CPPCLIENTCORRELATIONID")).toList();
    }

    // ---------------------------------------------------------------- US3 sc 4, SC-008

    @Nested
    @DisplayName("An answer applied while a worker is busy with the step (US3 sc 4, SC-008; FR-013, FR-039)")
    class BusyWorker {

        private final UUID hearing = UUID.randomUUID();

        /** D1's attendance recorded as sent a minute ago, its wait passed: the next run repeats it once. */
        private void attendanceWaitPassed() {
            PipelineRows.row(jdbc, hearing, IN_PROGRESS, "ATTENDANCE_SENT", "pending_defendant_id = '" + D1
                    + "', command_correlation_id = '" + attendanceId(hearing, 1, D1) + "', version_read = 3, "
                    + "step_started_at = now() - interval '1 minute', next_attempt_at = now() - interval '1 second'");
            holdSlot(hearing, 3);
        }

        @Test
        void a_repeat_that_passed_its_check_should_go_out_once_its_result_lose_and_its_answer_change_nothing()
                throws Exception {
            attendanceWaitPassed();
            final PausingRows paused = new PausingRows().pausing(Pause.AFTER_THE_CHECK);
            final CompletableFuture<Void> repeat = runAside(paused, ONE_REPEAT);
            assertThat(paused.awaitPaused()).as("the repeat passed its check").isTrue();
            final int recorded = version(hearing);

            assertThat(deliver(UUID.randomUUID(), ATTENDANCE, attendanceId(hearing, 1, D1),
                    attendancePayload(hearing, D1))).isTrue();
            final JdbcHearingRows next = new PausingRows();
            assertThat(poll(next, worker(next, WAIT), "next-instance")).as("the next poll, not waiting for the worker")
                    .isOne();
            final int afterNext = version(hearing);
            paused.release();
            repeat.get(PATIENCE.toSeconds(), TimeUnit.SECONDS);

            assertThat(idsSent()).as("D2's attendance, then the repeat already under way, once")
                    .containsExactly(attendanceId(hearing, 1, D2), attendanceId(hearing, 1, D1));
            assertThat(afterNext).isGreaterThan(recorded);
            assertThat(row(hearing)).as("the repeat's result lost its compare-and-set").containsEntry(ROW_VERSION, afterNext)
                    .containsEntry("confirmed", D1.toString()).containsEntry("pending", D2.toString())
                    .containsEntry("command_correlation_id", attendanceId(hearing, 1, D2));
            final UUID drawn = UUID.randomUUID();
            deliver(drawn, ATTENDANCE, attendanceId(hearing, 1, D1), attendancePayload(hearing, D1));
            assertThat(kept(drawn)).containsEntry("state", "APPLIED").containsEntry("reason", "ROW_MOVED_ON");
            assertThat(version(hearing)).isEqualTo(afterNext);
            assertThat(idsSent()).hasSize(2);
        }

        @Test
        void a_repeat_paused_before_its_check_should_never_be_sent() throws Exception {
            attendanceWaitPassed();
            final PausingRows paused = new PausingRows().pausing(Pause.BEFORE_THE_CHECK);
            final CompletableFuture<Void> repeat = runAside(paused, ONE_REPEAT);
            assertThat(paused.awaitPaused()).as("the repeat reached its check").isTrue();

            deliver(UUID.randomUUID(), ATTENDANCE, attendanceId(hearing, 1, D1), attendancePayload(hearing, D1));
            final int confirmed = version(hearing);
            paused.release();
            repeat.get(PATIENCE.toSeconds(), TimeUnit.SECONDS);

            assertThat(idsSent()).as("the repeat was not sent").isEmpty();
            assertThat(row(hearing)).containsEntry(ROW_VERSION, confirmed).containsEntry("confirmed", D1.toString())
                    .containsEntry("due", true).containsEntry("unclaimed", true);
            final JdbcHearingRows next = new PausingRows();
            poll(next, worker(next, WAIT), "next-instance");
            assertThat(idsSent()).containsExactly(attendanceId(hearing, 1, D2));
        }
    }

    // ---------------------------------------------------------------- US1 sc 6, SC-008

    @Nested
    @DisplayName("A resumed attempt's command under way when the earlier attempt's share settles or parks the row "
            + "(US1 sc 6, SC-008)")
    class ResumedAttempt {

        private final UUID hearing = UUID.randomUUID();

        /**
         * Attempt 2, as 006's resume writes it, after attempt 1's share was recorded as sent. 006
         * resumes past the save only a row whose save 005 confirmed, so the draft-ownership record names
         * this batch at the saved version (L + 1 = 4), as 004's resumed claim checks (FR-028).
         */
        private void resumed(final String command) {
            jdbc.sql("""
                            INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
                            VALUES (:h, CAST(:d AS date), 4, :b)""")
                    .param("h", hearing).param("d", DAY).param("b", BULK).update();
            final String earlier = shareId(hearing, 1);
            final String next = SHARE.equals(command)
                    ? "step = 'ATTENDANCE_SENT', confirmed_defendant_ids = '{" + D1 + "," + D2
                            + "}', command_correlation_id = '" + attendanceId(hearing, 2, D2) + "'"
                    : "step = 'DRAFT_SAVED'";
            PipelineRows.row(jdbc, hearing, IN_PROGRESS, "DRAFT_SAVED", "attempt = 2, version_read = 3, "
                    + "share_correlation_ids = ARRAY['" + earlier + "'], " + next);
            holdSlot(hearing, 3);
        }

        @ParameterizedTest(name = "{0} under way, the earlier attempt answering {1}")
        @CsvSource({"attendance, success", "attendance, 207", "share, success", "share, 207"})
        void the_one_request_under_way_should_go_out_and_nothing_after_it_and_the_row_change_once(
                final String command, final String earlierOutcome) throws Exception {
            resumed(command);
            WIREMOCK.stubFor(get(urlPathEqualTo("/hearing-query-api/query/api/rest/hearing/hearings/" + hearing
                    + "/" + DAY + "/share-results")).willReturn(okJson("{\"resultLines\": []}")));
            final PausingRows paused = new PausingRows().pausing(Pause.AFTER_THE_CHECK);
            final CompletableFuture<Void> underWay = runAside(paused, WAIT);
            assertThat(paused.awaitPaused()).as("the resumed attempt's command passed its check").isTrue();
            final int recorded = version(hearing);

            if (SUCCEEDED.equals(earlierOutcome)) {
                deliver(UUID.randomUUID(), SUCCESS, shareId(hearing, 1), hearingPayload(hearing));
            } else {
                deliver(UUID.randomUUID(), MANAGE, shareId(hearing, 1), state207(hearing));
            }
            final Map<String, Object> settled = row(hearing);
            paused.release();
            underWay.get(PATIENCE.toSeconds(), TimeUnit.SECONDS);
            final JdbcHearingRows next = new PausingRows();
            final int ranNext = poll(next, worker(next, WAIT), "next-instance");

            final String sent = SHARE.equals(command) ? shareId(hearing, 2) : attendanceId(hearing, 2, D1);
            assertThat(idsSent()).as("exactly the one request under way").containsExactly(sent);
            assertThat(ranNext).as("no further command").isZero();
            assertThat(settled).containsEntry(ROW_VERSION, recorded + 1).containsEntry(STATUS,
                    SUCCEEDED.equals(earlierOutcome) ? "SUCCESS" : "UNCONFIRMED");
            assertThat(row(hearing)).as("the worker's write lost; the row changed once").isEqualTo(settled);
            assertThat(slotsHeld()).isZero();
            final UUID drawn = UUID.randomUUID();
            if (SHARE.equals(command)) {
                deliver(drawn, MANAGE, shareId(hearing, 2), state207(hearing));
            } else {
                deliver(drawn, ATTENDANCE, attendanceId(hearing, 2, D1), attendancePayload(hearing, D1));
            }
            assertThat(kept(drawn)).as("the answer the request drew").containsEntry("state", "APPLIED")
                    .containsEntry("failure_count", 0);
            assertThat(row(hearing)).isEqualTo(settled);
            assertThat(WIREMOCK.findAll(getRequestedFor(urlPathMatching(".*/share-results"))))
                    .hasSize(SUCCEEDED.equals(earlierOutcome) ? 0 : 1);
            assertThat(idsSent()).hasSize(1);
        }
    }

    // ---------------------------------------------------------------- a save confirmed while UNCONFIRMED

    @Test
    @DisplayName("A save confirmed after a not-sent rollback, while UNCONFIRMED, starts the attendance afresh")
    void a_save_confirmed_twenty_minutes_after_its_send_while_unconfirmed_should_lead_to_the_first_attendance() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "UNCONFIRMED", "DRAFT_SENT", "command_correlation_id = '"
                + PipelineRows.saveId(hearing) + "', version_read = 3, attempts = 1, "
                + "step_started_at = now() - interval '20 minutes', next_attempt_at = NULL, "
                + "first_unconfirmed_at = now() - interval '5 minutes', last_unconfirmed_at = now() - interval '5 minutes'");
        final UUID eventId = UUID.randomUUID();

        deliver(eventId, SAVED, PipelineRows.saveId(hearing), hearingPayload(hearing));

        assertThat(kept(eventId)).containsEntry("state", "APPLIED").containsEntry("reason", "CHANGED");
        assertThat(row(hearing)).containsEntry(STATUS, IN_PROGRESS).containsEntry("step", "DRAFT_SAVED")
                .containsEntry("attempts", 0).containsEntry("started", false).containsEntry("due", true);
        final JdbcHearingRows rows = new PausingRows();
        assertThat(poll(rows, worker(rows, WAIT), "instance")).isOne();
        assertThat(idsSent()).containsExactly(attendanceId(hearing, 1, D1));
        assertThat(row(hearing)).containsEntry(STATUS, IN_PROGRESS).containsEntry("step", "ATTENDANCE_SENT")
                .containsEntry("pending", D1.toString()).containsEntry("failure_code", null);
    }

    // ---------------------------------------------------------------- test 35, US4 sc 5, FR-021

    /**
     * Test 35: two instances' workers, the outcomes and 006's writes on one batch at once. Each command
     * the workers send is answered through the intake (twice, as a redelivery), and every D1 answer again
     * under a new event id once the row has moved to D2. 006's writes, in 006's lock order: one row's D1
     * wait ended (UNCONFIRMED, slot then row, its slot freed) before its answer comes; one row given up
     * NOT_SHARED (batch, slot, row, roll-up) after its share was sent, before its success comes. Those two
     * answers are held back for deterministic coverage. A seventh row races its give-up against its share
     * success: both read the same row version and are held there until the other has read it, then both
     * write; exactly one loses its compare-and-set, whichever it is. Either way the row ends SUCCESS (a
     * give-up that wins is followed by the success judged again as a late success) and the batch
     * COMPLETED:7:7:0. Nothing is lost, nothing deadlocks, and the counts equal the rows.
     */
    @Test
    void the_pipeline_the_outcomes_and_reconciles_writes_on_one_batch_at_once_should_lose_nothing() throws Exception {
        final List<UUID> hearings = IntStream.range(0, 7).mapToObj(index -> UUID.randomUUID()).toList();
        hearings.forEach(hearing -> PipelineRows.row(jdbc, hearing, IN_PROGRESS, "DRAFT_SAVED", "version_read = 3"));
        final UUID unconfirmed = hearings.get(1);
        final UUID givenUp = hearings.get(4);
        final UUID racing = hearings.get(6);
        final AtomicBoolean done = new AtomicBoolean();
        final Map<String, UUID> answers = new ConcurrentHashMap<>();
        final Map<UUID, UUID> lateD1 = new ConcurrentHashMap<>();
        final Set<UUID> reconciled = ConcurrentHashMap.newKeySet();
        final RacedGiveUp race = new RacedGiveUp();

        final List<CompletableFuture<Void>> running = new ArrayList<>(Stream.of("instance-a", "instance-b")
                .map(owner -> polling(owner, done)).toList());
        running.add(CompletableFuture.runAsync(() -> {
            while (!done.get()) {
                reconcile(unconfirmed, givenUp, racing, reconciled, race);
            }
        }, threads));
        running.add(CompletableFuture.runAsync(() -> {
            while (!done.get()) {
                answer(answers, lateD1, new Held(unconfirmed, givenUp, racing), reconciled, race);
            }
        }, threads));
        final CompletableFuture<Void> finished = CompletableFuture.runAsync(() -> {
            while (!done.get()) {
                done.set(hearings.stream().allMatch(hearing -> "SUCCESS".equals(row(hearing).get(STATUS)))
                        || running.stream().anyMatch(CompletableFuture::isDone));
            }
        }, threads);
        try {
            finished.get(PATIENCE.toSeconds() * 2, TimeUnit.SECONDS);
        } finally {
            done.set(true);
            CompletableFuture.allOf(running.toArray(CompletableFuture[]::new)).handle((ignored, failed) -> null)
                    .get(PATIENCE.toSeconds(), TimeUnit.SECONDS);
        }
        for (final CompletableFuture<Void> each : running) {
            each.get(PATIENCE.toSeconds(), TimeUnit.SECONDS);
        }

        assertThat(reconciled).as("006's two held-back writes were made; the racing give-up may or may not have won")
                .contains(unconfirmed, givenUp).isSubsetOf(unconfirmed, givenUp, racing);
        assertThat(race.giveUpWon).as("the racing give-up was made").doesNotHaveNullValue();
        assertThat(race.giveUpVersion.get()).as("both read the same row version")
                .isNotNull().isEqualTo(race.successVersion.get());
        assertThat(race.successLost.get()).as("exactly one lost its compare-and-set: the success when the give-up won")
                .isEqualTo(race.giveUpWon.get());
        assertThat(reconciled.contains(racing)).isEqualTo(race.giveUpWon.get());
        assertThat(hearings).allSatisfy(hearing -> assertThat(row(hearing)).containsEntry(STATUS, "SUCCESS")
                .containsEntry("confirmed", D1 + "," + D2).containsEntry("inflight_slot", null));
        assertThat(slotsHeld()).isZero();
        assertThat(batch()).isEqualTo("COMPLETED:7:7:0");
        assertThat(idsSent()).as("each command once").hasSize(hearings.size() * 3).doesNotHaveDuplicates();
        assertThat(answers.values()).allSatisfy(eventId -> assertThat(kept(eventId)).containsEntry("state", "APPLIED")
                .containsEntry("reason", "CHANGED").containsEntry("failure_count", 0));
        assertThat(lateD1).as("an answer for D1 judged after the row moved to D2, for every row")
                .hasSize(hearings.size());
        assertThat(lateD1.values()).allSatisfy(eventId -> assertThat(kept(eventId)).containsEntry("state", "APPLIED")
                .containsEntry("failure_count", 0).doesNotContainEntry("reason", "CHANGED"));
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_event_inbox WHERE state <> 'APPLIED' OR failure_count > 0")
                .query(Integer.class).single()).as("no lost or failed application").isZero();
    }

    /** An instance polling until the test is done: its own row store and worker over the one database. */
    private CompletableFuture<Void> polling(final String owner, final AtomicBoolean done) {
        final JdbcHearingRows rows = new PausingRows();
        final PipelineWorker worker = worker(rows, WAIT);
        return CompletableFuture.runAsync(() -> {
            while (!done.get()) {
                poll(rows, worker, owner);
            }
        }, threads);
    }

    /**
     * 006's writes per 004's row contract, each a compare-and-set on the row as read, in 006's lock
     * order: the D1 wait ended (UNCONFIRMED, first and last UNCONFIRMED times, claim and due time
     * cleared), not final, locks the slot then the row and frees the slot with no roll-up, once D1's
     * attendance is recorded as sent and released; the give-up (NOT_SHARED), final, locks the batch, the
     * slot, then the row, and frees the slot and rolls the batch up, once the share is recorded as sent
     * and released. The racing row is given up the same way, once its success is being applied, held after
     * its row read until the success has read the same row version ({@link RacedGiveUp}).
     */
    private void reconcile(final UUID unconfirmed, final UUID givenUp, final UUID racing, final Set<UUID> reconciled,
                           final RacedGiveUp race) {
        if (!reconciled.contains(unconfirmed) && moved(unconfirmed, "pending_defendant_id = '" + D1 + "'", """
                status = 'UNCONFIRMED', first_unconfirmed_at = COALESCE(first_unconfirmed_at, now()),
                last_unconfirmed_at = now()""", false)) {
            reconciled.add(unconfirmed);
        }
        if (!reconciled.contains(givenUp) && moved(givenUp, "step = 'SHARE_SENT'", "status = 'NOT_SHARED'", true)) {
            reconciled.add(givenUp);
        }
        if (race.armed.get() && race.giveUpWon.get() == null && racedGiveUp(racing, race)) {
            reconciled.add(racing);
        }
    }

    /** Whether a row may be given up now: under way at its sent share, unclaimed and waiting on its answer. */
    private boolean readyForGiveUp(final UUID hearing) {
        return jdbc.sql("SELECT count(*) FROM bulk_resulting_hearing WHERE hearing_id = :h AND status = 'IN_PROGRESS' "
                + "AND claim_token IS NULL AND next_attempt_at > now() AND step = 'SHARE_SENT'").param("h", hearing)
                .query(Integer.class).single() == 1;
    }

    /**
     * The racing give-up, as {@link #moved} makes it, held between its row read and its locks until the
     * success being applied has read the row too; records whether its compare-and-set won. Nothing is
     * recorded while the row is not yet ready, so the next loop tries again.
     */
    private boolean racedGiveUp(final UUID racing, final RacedGiveUp race) {
        final OutcomeRollup rollup = new OutcomeRollup(jdbc, new NoOpPipelineObserver());
        return Boolean.TRUE.equals(new TransactionTemplate(transactionManager).execute(status -> {
            final List<Integer> version = jdbc.sql("SELECT row_version FROM bulk_resulting_hearing WHERE hearing_id = :h "
                            + "AND status = 'IN_PROGRESS' AND claim_token IS NULL AND next_attempt_at > now() "
                            + "AND step = 'SHARE_SENT'")
                    .param("h", racing).query(Integer.class).list();
            boolean changed = false;
            if (!version.isEmpty()) {
                race.giveUpVersion.set(version.getFirst());
                race.giveUpRead.countDown();
                RacedGiveUp.awaitOther(race.successRead);
                final boolean heldSlot = rollup.lockBatchAndSlot(BULK, racing);
                changed = jdbc.sql("""
                                UPDATE bulk_resulting_hearing SET status = 'NOT_SHARED', next_attempt_at = NULL,
                                  inflight_slot = NULL, claim_owner = NULL, claim_token = NULL, claim_expires_at = NULL,
                                  claim_deadline_at = NULL, row_version = row_version + 1, updated_at = now()
                                WHERE hearing_id = :h AND row_version = :v""")
                        .param("h", racing).param("v", version.getFirst()).update() == 1;
                if (changed) {
                    rollup.freeSlotAndRollUp(BULK, racing, heldSlot);
                } else {
                    status.setRollbackOnly();
                }
                race.giveUpWon.set(changed);
            }
            return changed;
        }));
    }

    /**
     * The racing row's give-up and share success, each held after reading the row until the other has
     * read it, so both write against the same row version. The success is applied through the service's
     * own applier over its real transactions, its first judgement (after its row read, before its locks
     * and compare-and-set) held; whether that application lost its compare-and-set is recorded.
     */
    private static final class RacedGiveUp {

        private final AtomicBoolean armed = new AtomicBoolean();
        private final CountDownLatch giveUpRead = new CountDownLatch(1);
        private final CountDownLatch successRead = new CountDownLatch(1);
        private final AtomicReference<Integer> giveUpVersion = new AtomicReference<>();
        private final AtomicReference<Integer> successVersion = new AtomicReference<>();
        private final AtomicReference<Boolean> giveUpWon = new AtomicReference<>();
        private final AtomicBoolean successLost = new AtomicBoolean();
        private final AtomicInteger judgements = new AtomicInteger();

        private static void awaitOther(final CountDownLatch read) {
            try {
                if (!read.await(PATIENCE.toSeconds(), TimeUnit.SECONDS)) {
                    throw new IllegalStateException("The other side of the race never read the row");
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("The race was interrupted", interrupted);
            }
        }

        /** The real transactions, the success's first judgement held until the give-up has read the row. */
        private OutcomeTransactions holdingTheFirstJudgement(final OutcomeTransactions real) {
            return new OutcomeTransactions() {
                @Override
                public Result applyOnce(final KeptEventKey key,
                                        final BiFunction<KeptEvent, HearingRowState, Decision> judge) {
                    final BiFunction<KeptEvent, HearingRowState, Decision> judging = judgements.getAndIncrement() == 0
                            ? (event, row) -> {
                                successVersion.set(row.rowVersion());
                                successRead.countDown();
                                awaitOther(giveUpRead);
                                return judge.apply(event, row);
                            }
                            : judge;
                    final Result result = real.applyOnce(key, judging);
                    if (result == Result.LOST) {
                        successLost.set(true);
                    }
                    return result;
                }

                @Override
                public Optional<SharedReadClaim> claimForRead(final KeptEventKey key) {
                    return real.claimForRead(key);
                }

                @Override
                public Result recordWithAnswer(final KeptEventKey key, final UUID token,
                                               final BiFunction<KeptEvent, HearingRowState, Decision> judge) {
                    return real.recordWithAnswer(key, token, judge);
                }
            };
        }
    }

    /** The intake as the service builds it, applying on the caller's thread through the racing applier. */
    private EventIntake racingIntake(final RacedGiveUp race) {
        final KeptEventStore store = context.getBean(KeptEventStore.class);
        final JdbcOutcomeTransactions real = new JdbcOutcomeTransactions(jdbc, new TransactionTemplate(transactionManager),
                new JdbcOutcomeTransactions.Timings(Duration.ofHours(1), Duration.ofMinutes(1)),
                new NoOpOutcomeEventObserver(), Clock.systemUTC(), new OutcomeRollup(jdbc, new NoOpPipelineObserver()),
                new NoOpTerminationPoints());
        final OutcomeEventApplier applier = new OutcomeEventApplier(race.holdingTheFirstJudgement(real), store,
                new NoOpOutcomeEventObserver(), context.getBean(HearingQueries.class));
        return new EventIntake(new JdbcIntakeLookup(jdbc), store, applier, context.getBean(OutcomeEventObserver.class),
                Clock.systemUTC(), Runnable::run);
    }

    /**
     * The rows whose answers wait: the D1 attendance of the row 006 moves UNCONFIRMED and the share success
     * of the row it gives up wait for 006's write; the racing row's success waits until the row may be given
     * up, then races the give-up.
     *
     * @param unconfirmed the row 006 moves UNCONFIRMED
     * @param givenUp     the row 006 gives up
     * @param racing      the row whose give-up races its success
     */
    private record Held(UUID unconfirmed, UUID givenUp, UUID racing) {
    }

    private boolean moved(final UUID hearing, final String when, final String to, final boolean finalMove) {
        final OutcomeRollup rollup = new OutcomeRollup(jdbc, new NoOpPipelineObserver());
        return Boolean.TRUE.equals(new TransactionTemplate(transactionManager).execute(status -> {
            final List<Integer> version = jdbc.sql("SELECT row_version FROM bulk_resulting_hearing WHERE hearing_id = :h "
                            + "AND status = 'IN_PROGRESS' AND claim_token IS NULL AND next_attempt_at > now() AND " + when)
                    .param("h", hearing).query(Integer.class).list();
            boolean changed = false;
            if (!version.isEmpty()) {
                final boolean heldSlot = finalMove ? rollup.lockBatchAndSlot(BULK, hearing)
                        : rollup.lockSlot(BULK, hearing);
                changed = jdbc.sql("UPDATE bulk_resulting_hearing SET " + to + """
                                , next_attempt_at = NULL, inflight_slot = NULL, claim_owner = NULL, claim_token = NULL,
                                  claim_expires_at = NULL, claim_deadline_at = NULL, row_version = row_version + 1,
                                  updated_at = now()
                                WHERE hearing_id = :h AND row_version = :v""")
                        .param("h", hearing).param("v", version.getFirst()).update() == 1;
                if (changed && finalMove) {
                    rollup.freeSlotAndRollUp(BULK, hearing, heldSlot);
                } else if (changed) {
                    rollup.freeSlot(BULK, hearing, heldSlot);
                } else {
                    status.setRollbackOnly();
                }
            }
            return changed;
        }));
    }

    /**
     * Hearing's side: each command sent is answered once through the intake and again as a redelivery;
     * the answers of the two rows 006 moves wait for 006's write, and the racing row's success waits until
     * the row may be given up and is then applied racing the give-up; every row's D1 answer is delivered
     * again under a new event id once the row awaits D2.
     */
    private void answer(final Map<String, UUID> answers, final Map<UUID, UUID> lateD1, final Held held,
                        final Set<UUID> reconciled, final RacedGiveUp race) {
        for (final String id : idsSent()) {
            final String[] parts = id.split(":");
            final UUID hearing = UUID.fromString(parts[1]);
            final boolean share = SHARE.equals(parts[4]);
            final boolean waitsFor006 = share ? hearing.equals(held.givenUp())
                    : hearing.equals(held.unconfirmed()) && D1.toString().equals(parts[5]);
            final boolean racingShare = share && hearing.equals(held.racing());
            if (!answers.containsKey(id) && (!waitsFor006 || reconciled.contains(hearing))
                    && (!racingShare || readyForGiveUp(hearing))) {
                final UUID eventId = UUID.randomUUID();
                final String name = share ? SUCCESS : ATTENDANCE;
                final String payload = share ? hearingPayload(hearing)
                        : attendancePayload(hearing, UUID.fromString(parts[5]));
                if (racingShare) {
                    race.armed.set(true);
                    final EventIntake intake = racingIntake(race);
                    final String envelope = envelope(eventId, name, id, payload);
                    intake.accept(EnvelopeReader.read(envelope));
                    intake.accept(EnvelopeReader.read(envelope));
                } else {
                    deliver(eventId, name, id, payload);
                    deliver(eventId, name, id, payload);
                }
                answers.put(id, eventId);
            }
            if (!share && D1.toString().equals(parts[5]) && !lateD1.containsKey(hearing)
                    && D2.toString().equals(row(hearing).get("pending"))) {
                final UUID late = UUID.randomUUID();
                deliver(late, ATTENDANCE, id, attendancePayload(hearing, D1));
                lateD1.put(hearing, late);
            }
        }
    }
}

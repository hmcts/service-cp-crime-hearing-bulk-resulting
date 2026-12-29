package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D1;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D2;

import com.github.benmanes.caffeine.cache.Ticker;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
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
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.batch.RunFence;
import uk.gov.hmcts.cp.bulkresulting.config.PipelineProperties;
import uk.gov.hmcts.cp.bulkresulting.config.ReconcileConfiguration;
import uk.gov.hmcts.cp.bulkresulting.cp.HearingCommandClient;
import uk.gov.hmcts.cp.bulkresulting.cp.NotepadDefinitionsClient;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Backoff;
import uk.gov.hmcts.cp.bulkresulting.pipeline.HearingRowRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineWorker;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.TemplatePass;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.StatusChange;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileObserver;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 006 User Story 1 (scenarios 1 to 3; SC-001; FR-001 to FR-003): 004's poller and worker, with dispatch
 * {@code unguarded}, applying 006's expired-wait rule ({@link ReconcileExpiredWaitRule}) and move
 * ({@link JdbcReconcileStore}) against a real PostgreSQL. Hearing accepts every command (WireMock) and
 * no event is published, so a sent command's wait of 3 s always runs out: a save or a share is moved
 * to UNCONFIRMED, an attendance is repeated once with the same id and value and then moved. With
 * {@code ReconcileWiringIT}, it covers 004 plan.md's {@code ExpiredWaitWiringIT} cases. Polls are
 * made by the test, every 100 ms. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.pipeline.dispatch=unguarded", "bulkresulting.pipeline.poll-interval=1h"})
class ExpiredWaitIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());

    private static final String COMMANDS_PATH = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final String CORRELATION = "CPPCLIENTCORRELATIONID";
    private static final String UNCONFIRMED = "UNCONFIRMED";
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final Duration CONNECT = Duration.ofMillis(500);
    private static final Duration READ = Duration.ofSeconds(1);
    /** Past the read timeout: the command reaches hearing and its answer never arrives in time. */
    private static final int SLOW_ANSWER_MILLIS = 1500;
    private static final Duration RESERVE = Duration.ofSeconds(1);
    private static final Duration IDLE = Duration.ofMillis(500);
    private static final Duration DEADLINE = Duration.ofSeconds(60);
    private static final Duration SHORT_DEADLINE = Duration.ofSeconds(2);
    private static final Duration CLAIM = Duration.ofMinutes(2);
    private static final Duration SEND_WINDOW = Duration.ofSeconds(5);
    /** 004's event wait, scaled from the starting 60 s to 3 s (a factor of 20). */
    private static final Duration EVENT_WAIT = Duration.ofSeconds(3);
    /** SC-001's 70 s from a save's or a share's send, at the same scale. */
    private static final Duration SAVE_OR_SHARE_BOUND = Duration.ofMillis(3500);
    /** SC-001's 130 s from an attendance's first send, at the same scale. */
    private static final Duration ATTENDANCE_BOUND = Duration.ofMillis(6500);
    private static final Duration POLL = Duration.ofMillis(100);
    private static final Duration AT_MOST = Duration.ofSeconds(20);
    private static final Backoff BACKOFF = new Backoff(List.of(Duration.ofSeconds(5), Duration.ofSeconds(10),
            Duration.ofSeconds(20), Duration.ofSeconds(40)), Duration.ofMinutes(2), Duration.ofMinutes(15));

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ReadStep readStep;

    @Autowired
    private JdbcReconcileStore contextStore;

    @Autowired
    private PipelineProperties pipelineSettings;

    private final UUID hearing = UUID.randomUUID();
    private final RecordingObserver observer = new RecordingObserver();
    private final List<MoveCall> moves = new CopyOnWriteArrayList<>();
    private final ExecutorService runs = Executors.newSingleThreadExecutor();
    private List<Map<String, Object>> leaseRows;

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

    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
        WIREMOCK.stubFor(post(urlPathMatching(COMMANDS_PATH + "(/.*)?")).willReturn(aResponse().withStatus(202)));
        WIREMOCK.stubFor(get(urlPathEqualTo(PipelineRows.DEFINITIONS_PATH)).willReturn(okJson(PipelineRows.DEFINITIONS)));
        PipelineRows.clear(jdbc);
        PipelineRows.batch(jdbc, "NOT_PRESENT");
        jdbc.sql("DELETE FROM bulk_job_lock").update();
        jdbc.sql("""
                        INSERT INTO bulk_job_lock (name, lock_until, locked_at, locked_by)
                        VALUES ('expired-wait-it', TIMESTAMPTZ '2026-12-01 10:00:00Z', TIMESTAMPTZ '2026-12-01 09:59:00Z',
                                'expired-wait-it')""").update();
        leaseRows = jdbc.sql("SELECT * FROM bulk_job_lock ORDER BY name").query().listOfRows();
        jdbc.sql("CREATE TABLE IF NOT EXISTS expired_wait_it_cutoff (seen TEXT)").update();
        jdbc.sql("DELETE FROM expired_wait_it_cutoff").update();
        jdbc.sql("""
                        CREATE OR REPLACE FUNCTION expired_wait_it_note_cutoff() RETURNS trigger AS $$
                        BEGIN
                            INSERT INTO expired_wait_it_cutoff (seen)
                            VALUES (COALESCE(current_setting('bulkresulting.run_cutoff', true), ''));
                            RETURN NEW;
                        END $$ LANGUAGE plpgsql""").update();
        jdbc.sql("""
                        CREATE TRIGGER expired_wait_it_row_cutoff BEFORE UPDATE ON bulk_resulting_hearing
                        FOR EACH ROW EXECUTE FUNCTION expired_wait_it_note_cutoff()""").update();
        jdbc.sql("""
                        CREATE TRIGGER expired_wait_it_slot_cutoff BEFORE UPDATE ON bulk_inflight
                        FOR EACH ROW EXECUTE FUNCTION expired_wait_it_note_cutoff()""").update();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        runs.shutdownNow();
        assertThat(runs.awaitTermination(30, TimeUnit.SECONDS)).as("worker stopped").isTrue();
        jdbc.sql("DROP TRIGGER IF EXISTS expired_wait_it_row_cutoff ON bulk_resulting_hearing").update();
        jdbc.sql("DROP TRIGGER IF EXISTS expired_wait_it_slot_cutoff ON bulk_inflight").update();
        jdbc.sql("DROP FUNCTION IF EXISTS expired_wait_it_note_cutoff()").update();
        jdbc.sql("DROP TRIGGER IF EXISTS expired_wait_it_skip_release ON bulk_inflight").update();
        jdbc.sql("DROP FUNCTION IF EXISTS expired_wait_it_skip_release()").update();
        jdbc.sql("DROP TRIGGER IF EXISTS expired_wait_it_slow_move ON bulk_resulting_hearing").update();
        jdbc.sql("DROP FUNCTION IF EXISTS expired_wait_it_slow_move()").update();
        jdbc.sql("DROP TRIGGER IF EXISTS expired_wait_it_bounds ON bulk_resulting_hearing").update();
        jdbc.sql("DROP FUNCTION IF EXISTS expired_wait_it_note_bounds()").update();
        jdbc.sql("DROP TABLE IF EXISTS expired_wait_it_bounds").update();
        jdbc.sql("DROP TRIGGER IF EXISTS expired_wait_it_release_bounds ON bulk_inflight").update();
        jdbc.sql("DROP FUNCTION IF EXISTS expired_wait_it_note_release_bounds()").update();
        jdbc.sql("DROP TABLE IF EXISTS expired_wait_it_release_bounds").update();
        jdbc.sql("DELETE FROM bulk_job_lock").update();
    }

    // ---- set-up ----

    private JdbcReconcileStore store() {
        return new JdbcReconcileStore(jdbc, ReconcileConfiguration.moveTransactions(transactionManager),
                Duration.ofMinutes(30), EVENT_WAIT, Duration.ofHours(24), IDLE, RESERVE, new RunFence(jdbc,
                        ReconcileConfiguration.fenceTransactions(transactionManager), System::nanoTime),
                new NoOpPipelineObserver(), 10);
    }

    /** The move with the given idle limit, pausing for the given time once it holds the slot and the row. */
    private JdbcReconcileStore pausingStore(final Duration idleLimit, final Duration pause) {
        return new JdbcReconcileStore(jdbc, ReconcileConfiguration.moveTransactions(transactionManager),
                Duration.ofMinutes(30), EVENT_WAIT, Duration.ofHours(24), idleLimit, RESERVE, new RunFence(jdbc,
                        ReconcileConfiguration.fenceTransactions(transactionManager), System::nanoTime),
                new NoOpPipelineObserver(), 10) {
            @Override
            protected void pauseAt(final PausePoint point) {
                try {
                    TimeUnit.MILLISECONDS.sleep(pause.toMillis());
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("The test's pause was interrupted", interrupted);
                }
            }
        };
    }

    private JdbcHearingRows rows(final Duration deadline) {
        return new JdbcHearingRows(jdbc, new TransactionTemplate(transactionManager), new JdbcHearingRows.Settings(CLAIM,
                deadline, BACKOFF.budget(), RESERVE, IDLE, 10), observer, new JdbcDraftOwners(jdbc));
    }

    /** One instance: 004's row store, worker and poller, with 006's rule and move. */
    private PipelinePoller instance(final Duration deadline, final ExpiredWaitRule rule) {
        final JdbcHearingRows rows = rows(deadline);
        final PipelineWorker worker = new PipelineWorker(rows, new HearingCommandClient(Loopback.baseUrl(WIREMOCK),
                CONNECT, READ), new JdbcBatches(jdbc), new NotepadDefinitionsClient(Loopback.baseUrl(WIREMOCK), CONNECT,
                READ, new NoOpCallObserver(), BACKOFF.budget(), Ticker.systemTicker(), 10), readStep,
                rule, new WatchedMove(store()), new PipelineWorker.Settings(EVENT_WAIT,
                SEND_WINDOW, CONNECT.plus(READ), RESERVE, IDLE, BACKOFF), observer, Clock.systemUTC());
        return new PipelinePoller(() -> true, () -> true, rows, new TemplatePass(rows), worker, runs, 1, observer);
    }

    private PipelinePoller instance() {
        return instance(DEADLINE, new ReconcileExpiredWaitRule());
    }

    /** Re-seeds the suite's hearing at the step its next command starts from. */
    private void seed(final String step, final String extra) {
        PipelineRows.row(jdbc, hearing, IN_PROGRESS, step, extra);
    }

    private void seedForSave(final String extra) {
        seed("READ", extra);
    }

    private void seedForAttendance() {
        seed("DRAFT_SAVED", "");
    }

    private void seedForShare() {
        seed("ATTENDANCE_SENT", "confirmed_defendant_ids = ARRAY['" + D1 + "', '" + D2 + "']::uuid[],"
                + " command_correlation_id = '" + PipelineRows.attendanceId(hearing, D2) + "'");
    }

    private static void slowAnswers() {
        WIREMOCK.stubFor(post(urlPathMatching(COMMANDS_PATH + "(/.*)?"))
                .willReturn(aResponse().withStatus(202).withFixedDelay(SLOW_ANSWER_MILLIS)));
    }

    /** Polls every 100 ms until the condition holds. */
    private static void pollUntil(final PipelinePoller poller, final BooleanSupplier condition) {
        await().atMost(AT_MOST).pollDelay(Duration.ZERO).pollInterval(POLL).until(() -> {
            poller.poll();
            return condition.getAsBoolean();
        });
    }

    /** Polls until 004 has called the move once; the move's answer is then asserted. */
    private void pollUntilMoveCalled(final PipelinePoller poller) {
        pollUntil(poller, () -> !moves.isEmpty());
    }

    // ---- reads ----

    private String status() {
        return jdbc.sql("SELECT status FROM bulk_resulting_hearing WHERE hearing_id = :h").param("h", hearing)
                .query(String.class).single();
    }

    private Map<String, Object> moved() {
        return jdbc.sql("""
                        SELECT status, step, row_version, inflight_slot, claim_owner, claim_token, claim_expires_at,
                               claim_deadline_at, next_attempt_at, first_unconfirmed_at, last_unconfirmed_at, updated_at,
                               command_correlation_id, step_started_at
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    private boolean holdsSlot() {
        return jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id = :h").param("h", hearing)
                .query(Integer.class).single() == 1;
    }

    private static List<LoggedRequest> commandsSent() {
        final List<LoggedRequest> sent = new ArrayList<>(
                WIREMOCK.findAll(postRequestedFor(urlPathMatching(COMMANDS_PATH + "(/.*)?"))));
        sent.sort(Comparator.comparing(LoggedRequest::getLoggedDate));
        return sent;
    }

    private static List<String> idsSent() {
        return commandsSent().stream().map(request -> request.getHeader(CORRELATION)).toList();
    }

    /** A timestamp column, as the row map gives it. */
    private static Instant instant(final Object column) {
        return ((Timestamp) column).toInstant();
    }

    // ---- assertions ----

    /** The move's whole write (FR-003): UNCONFIRMED, slot free, claim and due time cleared, both times t. */
    private void assertMovedOnce(final String step) {
        final Map<String, Object> row = moved();
        assertThat(row.get("status")).as("expected UNCONFIRMED").isEqualTo(UNCONFIRMED);
        assertThat(moves).as("one move made").hasSize(1);
        final MoveCall move = moves.getFirst();
        assertThat(move.moved()).as("the move committed").isTrue();
        assertThat(row.get("step")).as("the step kept").isEqualTo(step);
        assertThat(row.get("row_version")).as("row_version + 1").isEqualTo(move.rowVersion() + 1);
        assertThat(row.get("inflight_slot")).as("inflight_slot NULL").isNull();
        assertThat(holdsSlot()).as("the slot free").isFalse();
        assertThat(Arrays.asList(row.get("claim_owner"), row.get("claim_token"), row.get("claim_expires_at"),
                row.get("claim_deadline_at"), row.get("next_attempt_at"))).as("claim and next_attempt_at cleared")
                .containsOnlyNulls();
        assertThat(row.get("first_unconfirmed_at")).as("first_unconfirmed_at = last_unconfirmed_at = t").isNotNull()
                .isEqualTo(row.get("last_unconfirmed_at"));
        assertThat(instant(row.get("updated_at"))).as("updated_at changed")
                .isAfter(move.updatedBefore());
        assertThat(observer.unconfirmed).as("movedToUnconfirmed once per committed move").hasSize(1);
        assertThat(observer.unconfirmed.getFirst().change().hearingId()).isEqualTo(hearing);
    }

    /**
     * SC-001 for a save or a share, on the database clock alone: t (last_unconfirmed_at) is at or after the
     * send's next_attempt_at, and within the scaled 70 s of the send's record (next_attempt_at less the event
     * wait, written before the send), so the bound is never met by a gap between two clocks.
     */
    private void assertWithinTheBoundOfItsSend() {
        final Instant moved = instant(moved().get("last_unconfirmed_at"));
        final Instant due = moves.getFirst().dueBefore();
        assertThat(moved).as("moved only once the wait ran out").isAfterOrEqualTo(due);
        assertThat(Duration.between(due.minus(EVENT_WAIT), moved))
                .as("within SC-001's 70 s of the send, scaled, on the database clock").isLessThan(SAVE_OR_SHARE_BOUND);
    }

    private void assertNoFurtherCommand(final PipelinePoller poller) throws InterruptedException {
        final int sent = commandsSent().size();
        for (int poll = 0; poll < 10; poll++) {
            poller.poll();
            TimeUnit.MILLISECONDS.sleep(POLL.toMillis());
        }
        assertThat(commandsSent()).as("no further command").hasSize(sent);
        assertThat(status()).as("still UNCONFIRMED").isEqualTo(UNCONFIRMED);
    }

    private void assertNoRunCutoffNorLease() {
        assertThat(jdbc.sql("SELECT seen FROM expired_wait_it_cutoff").query(String.class).list())
                .as("no write of the pipeline or the move set bulkresulting.run_cutoff").isNotEmpty().containsOnly("");
        assertThat(jdbc.sql("SELECT * FROM bulk_job_lock ORDER BY name").query().listOfRows())
                .as("bulk_job_lock untouched").isEqualTo(leaseRows);
    }

    // ---- scenarios ----

    @Nested
    @DisplayName("A save or a share with no outcome (scenario 1)")
    class SaveAndShare {

        @Test
        void an_expired_save_should_be_moved_to_unconfirmed_with_its_slot_freed() throws InterruptedException {
            seedForSave("");
            final PipelinePoller poller = instance();

            pollUntilMoveCalled(poller);

            assertMovedOnce("DRAFT_SENT");
            assertThat(idsSent()).as("the save sent once").containsExactly(PipelineRows.saveId(hearing));
            assertWithinTheBoundOfItsSend();
            assertNoFurtherCommand(poller);
            assertNoRunCutoffNorLease();
        }

        @Test
        void an_expired_share_should_be_moved_to_unconfirmed_with_its_slot_freed() throws InterruptedException {
            seedForShare();
            final PipelinePoller poller = instance();

            pollUntilMoveCalled(poller);

            assertMovedOnce("SHARE_SENT");
            assertThat(idsSent()).as("the share sent once").containsExactly(PipelineRows.shareId(hearing));
            assertWithinTheBoundOfItsSend();
            assertNoFurtherCommand(poller);
            assertNoRunCutoffNorLease();
        }

        @Test
        void a_row_unconfirmed_before_should_keep_its_first_unconfirmed_time_on_a_second_move() {
            final OffsetDateTime first = OffsetDateTime.parse("2026-12-01T09:00:00Z");
            final OffsetDateTime last = OffsetDateTime.parse("2026-12-01T09:10:00Z");
            seedForSave("first_unconfirmed_at = TIMESTAMPTZ '" + first + "', last_unconfirmed_at = TIMESTAMPTZ '"
                    + last + "'");
            final PipelinePoller poller = instance();

            pollUntilMoveCalled(poller);

            final Map<String, Object> row = moved();
            assertThat(row.get("status")).as("expected UNCONFIRMED").isEqualTo(UNCONFIRMED);
            assertThat(instant(row.get("first_unconfirmed_at"))).as("first_unconfirmed_at kept")
                    .isEqualTo(first.toInstant());
            assertThat(instant(row.get("last_unconfirmed_at"))).as("last_unconfirmed_at = t")
                    .isAfter(last.toInstant());
            assertThat(holdsSlot()).as("the slot free").isFalse();
        }
    }

    @Nested
    @DisplayName("An attendance with no outcome (scenario 2)")
    class Attendance {

        @Test
        void an_expired_attendance_should_be_repeated_once_with_its_id_and_value_then_moved() throws InterruptedException {
            seedForAttendance();
            final PipelinePoller poller = instance();

            pollUntilMoveCalled(poller);

            assertMovedOnce("ATTENDANCE_SENT");
            final String id = PipelineRows.attendanceId(hearing, D1);
            final List<LoggedRequest> sent = commandsSent();
            assertThat(idsSent()).as("sent, then repeated once with the same id").containsExactly(id, id);
            assertThat(sent.get(1).getBodyAsString()).as("the same value").isEqualTo(sent.get(0).getBodyAsString());
            assertThat(sent.get(1).getUrl()).isEqualTo(sent.get(0).getUrl());
            assertThat(observer.repeats).as("one repeat").hasValue(1);
            final Map<String, Object> row = moved();
            final Instant moved = instant(row.get("last_unconfirmed_at"));
            assertThat(moved).as("moved only once the repeat's wait ran out").isAfterOrEqualTo(moves.getFirst().dueBefore());
            assertThat(Duration.between(instant(row.get("step_started_at")), moved))
                    .as("within SC-001's 130 s of the first send, scaled; both on the database clock, from the first"
                            + " send's record (step_started_at, before the send) to t").isLessThan(ATTENDANCE_BOUND);
            assertNoFurtherCommand(poller);
            assertNoRunCutoffNorLease();
        }
    }

    @Nested
    @DisplayName("A command timed out after sending (scenario 3)")
    class TimedOutAfterSending {

        @Test
        void a_save_timed_out_after_sending_should_be_moved_to_unconfirmed() throws InterruptedException {
            slowAnswers();
            seedForSave("");
            final PipelinePoller poller = instance();

            pollUntilMoveCalled(poller);

            assertMovedOnce("DRAFT_SENT");
            assertThat(observer.uncertain).as("the send was uncertain").hasValue(1);
            assertThat(idsSent()).containsExactly(PipelineRows.saveId(hearing));
            assertNoFurtherCommand(poller);
        }

        @Test
        void a_share_timed_out_after_sending_should_be_moved_to_unconfirmed() throws InterruptedException {
            slowAnswers();
            seedForShare();
            final PipelinePoller poller = instance();

            pollUntilMoveCalled(poller);

            assertMovedOnce("SHARE_SENT");
            assertThat(observer.uncertain).as("the send was uncertain").hasValue(1);
            assertThat(idsSent()).containsExactly(PipelineRows.shareId(hearing));
            assertNoFurtherCommand(poller);
        }

        @Test
        void an_attendance_timed_out_after_sending_should_be_repeated_first_then_moved() throws InterruptedException {
            slowAnswers();
            seedForAttendance();
            final PipelinePoller poller = instance();

            pollUntilMoveCalled(poller);

            assertMovedOnce("ATTENDANCE_SENT");
            final String id = PipelineRows.attendanceId(hearing, D1);
            assertThat(idsSent()).as("counted as sent: repeated once first").containsExactly(id, id);
            assertThat(observer.uncertain).as("both sends uncertain").hasValue(2);
            assertNoFurtherCommand(poller);
        }
    }

    @Test
    @DisplayName("An outcome recorded before the wait passes moves the row on as normal")
    void an_outcome_before_the_wait_passes_should_move_the_row_on() {
        seedForSave("");
        final PipelinePoller poller = instance();
        pollUntil(poller, () -> "DRAFT_SENT".equals(moved().get("step")) && moved().get("claim_token") == null);

        PipelineRows.saved(jdbc, hearing);
        pollUntil(poller, () -> "ATTENDANCE_SENT".equals(moved().get("step")));

        assertThat(status()).isEqualTo(IN_PROGRESS);
        assertThat(moves).as("no move to UNCONFIRMED").isEmpty();
        assertThat(observer.unconfirmed).isEmpty();
        assertThat(idsSent()).as("the save, then the first attendance")
                .containsExactly(PipelineRows.saveId(hearing), PipelineRows.attendanceId(hearing, D1));
        assertThat(holdsSlot()).as("the slot still held").isTrue();
    }

    @Test
    @DisplayName("A move whose processing deadline passes while it waits on the row lock is lost")
    void a_move_past_its_deadline_while_waiting_on_the_row_lock_should_be_lost() throws Exception {
        seed("DRAFT_SENT", "command_correlation_id = '" + PipelineRows.saveId(hearing) + "', step_started_at = now()");
        final RowLockHolder holder = new RowLockHolder();
        final ExpiredWaitRule rule = (step, id, marker) -> {
            holder.lock();
            return new ReconcileExpiredWaitRule().decide(step, id, marker);
        };
        final PipelinePoller poller = instance(SHORT_DEADLINE, rule);
        try {
            poller.poll();
            await().atMost(AT_MOST).until(() -> !moves.isEmpty());
        } finally {
            holder.releaseOncePastTheDeadline();
        }

        final MoveCall move = moves.getFirst();
        assertThat(move.moved()).as("lost").isFalse();
        final Map<String, Object> row = moved();
        assertThat(row.get("status")).as("nothing written").isEqualTo(IN_PROGRESS);
        assertThat(row.get("step")).isEqualTo("DRAFT_SENT");
        assertThat(row.get("row_version")).as("the version the worker held").isEqualTo(move.rowVersion());
        assertThat(row.get("first_unconfirmed_at")).isNull();
        assertThat(row.get("last_unconfirmed_at")).isNull();
        assertThat(row.get("inflight_slot")).as("slot recorded").isNotNull();
        assertThat(holdsSlot()).as("slot held").isTrue();
        assertThat(row.get("claim_token")).as("004's own claim, left to expire").isNotNull();
        assertThat(holder.claimLiveAtRelease).as("the claim was still live after the deadline").isTrue();
        assertThat(observer.lost).as("004 ended its run on a lost write").hasValue(1);
        assertThat(observer.unconfirmed).as("no movedToUnconfirmed").isEmpty();
        assertThat(idsSent()).as("nothing sent").isEmpty();
    }

    @Nested
    @DisplayName("The move's compare-and-set, called directly")
    class CompareAndSet {

        private PipelineRow claimed() {
            return claimed(DEADLINE);
        }

        private PipelineRow claimed(final Duration deadline) {
            seed("DRAFT_SENT", "command_correlation_id = '" + PipelineRows.saveId(hearing) + "'");
            final List<PipelineRow> claimed = rows(deadline).claim("expired-wait-it", 1, Set.of(BULK));
            assertThat(claimed).hasSize(1);
            return claimed.getFirst();
        }

        /** The move, called directly, its answer asserted lost with nothing written and the slot held. */
        private void assertLost(final HearingRowRef ref, final int rowVersion, final UUID claimToken) {
            final Map<String, Object> before = moved();

            assertThat(store().moveToUnconfirmed(ref, rowVersion, claimToken)).as("lost").isFalse();

            assertThat(moved()).as("nothing written").isEqualTo(before);
            assertThat(holdsSlot()).as("slot held").isTrue();
        }

        @Test
        void a_stale_version_should_be_lost_with_nothing_written() {
            final PipelineRow row = claimed();

            assertLost(row.ref(), row.rowVersion() - 1, row.claimToken());
        }

        @Test
        void another_claim_should_be_lost_with_nothing_written() {
            final PipelineRow row = claimed();

            assertLost(row.ref(), row.rowVersion(), UUID.randomUUID());
        }

        @Test
        void no_such_row_should_be_lost_with_nothing_written() {
            final PipelineRow row = claimed();

            assertLost(new HearingRowRef(BULK, UUID.randomUUID()), row.rowVersion(), row.claimToken());
        }

        @Test
        void a_row_no_longer_in_progress_should_be_lost_with_nothing_written() {
            final PipelineRow row = claimed();
            // PENDING: the only other status the schema lets hold a slot.
            jdbc.sql("UPDATE bulk_resulting_hearing SET status = 'PENDING' WHERE hearing_id = :h")
                    .param("h", hearing).update();

            assertLost(row.ref(), row.rowVersion(), row.claimToken());
        }

        @Test
        void a_row_at_an_unsent_step_should_be_lost_with_nothing_written() {
            final PipelineRow row = claimed();
            jdbc.sql("UPDATE bulk_resulting_hearing SET step = 'READ' WHERE hearing_id = :h")
                    .param("h", hearing).update();

            assertLost(row.ref(), row.rowVersion(), row.claimToken());
        }

        /** The move, started on the worker's thread while the test holds one of the hearing's locks. */
        private Future<Boolean> moveWaitingOnALock(final PipelineRow row) {
            return runs.submit(() -> store().moveToUnconfirmed(row.ref(), row.rowVersion(), row.claimToken()));
        }

        @Test
        void a_row_repointed_to_another_slot_while_the_move_waits_on_its_slot_should_be_lost() throws Exception {
            final PipelineRow row = claimed();
            final int other = jdbc.sql("SELECT min(token_id) FROM bulk_inflight WHERE hearing_id IS NULL")
                    .query(Integer.class).single();
            final Future<Boolean> move;
            try (SessionLock holder = new SessionLock(SessionLock.SLOT_LOCK)) {
                move = moveWaitingOnALock(row);
                holder.awaitTheMoveWaitingOn("bulk_inflight");
                holder.commitAfter("UPDATE bulk_resulting_hearing SET inflight_slot = " + other
                        + " WHERE hearing_id = ?");
            }

            assertThat(move.get(AT_MOST.toSeconds(), TimeUnit.SECONDS)).as("lost on the row's re-check").isFalse();
            final Map<String, Object> after = moved();
            assertThat(after.get("status")).as("nothing written").isEqualTo(IN_PROGRESS);
            assertThat(after.get("row_version")).isEqualTo(row.rowVersion());
            assertThat(((Number) after.get("inflight_slot")).intValue()).as("the slot the test repointed it to")
                    .isEqualTo(other);
            assertThat(after.get("first_unconfirmed_at")).isNull();
            assertThat(holdsSlot()).as("the slot first read still held").isTrue();
        }

        @Test
        void a_claim_taken_over_while_the_move_waits_on_its_slot_should_be_lost() throws Exception {
            final PipelineRow row = claimed();
            final Future<Boolean> move;
            try (SessionLock holder = new SessionLock(SessionLock.SLOT_LOCK)) {
                move = moveWaitingOnALock(row);
                holder.awaitTheMoveWaitingOn("bulk_inflight");
                holder.commitAfter("UPDATE bulk_resulting_hearing SET claim_token = gen_random_uuid()"
                        + " WHERE hearing_id = ?");
            }

            assertThat(move.get(AT_MOST.toSeconds(), TimeUnit.SECONDS)).as("lost on the claim").isFalse();
            final Map<String, Object> after = moved();
            assertThat(after.get("status")).as("nothing written").isEqualTo(IN_PROGRESS);
            assertThat(after.get("row_version")).isEqualTo(row.rowVersion());
            assertThat(after.get("claim_token")).as("the other claim kept").isNotNull()
                    .isNotEqualTo(row.claimToken());
            assertThat(after.get("first_unconfirmed_at")).isNull();
            assertThat(holdsSlot()).as("slot held").isTrue();
        }

        @Test
        void a_processing_deadline_passed_while_the_move_waits_on_its_slot_should_be_lost() throws Exception {
            final PipelineRow row = claimed();
            final Future<Boolean> move;
            try (SessionLock holder = new SessionLock(SessionLock.SLOT_LOCK)) {
                move = moveWaitingOnALock(row);
                holder.awaitTheMoveWaitingOn("bulk_inflight");
                holder.commitAfter("UPDATE bulk_resulting_hearing SET claim_deadline_at = clock_timestamp()"
                        + " WHERE hearing_id = ?");
            }

            assertThat(move.get(AT_MOST.toSeconds(), TimeUnit.SECONDS)).as("lost: D, set after the move's transaction"
                    + " began and before it got the slot, had passed at t = clock_timestamp()").isFalse();
            final Map<String, Object> after = moved();
            assertThat(after.get("status")).as("nothing written").isEqualTo(IN_PROGRESS);
            assertThat(after.get("row_version")).isEqualTo(row.rowVersion());
            assertThat(after.get("claim_token")).as("004's own claim, left to expire").isEqualTo(row.claimToken());
            assertThat(after.get("first_unconfirmed_at")).isNull();
            assertThat(holdsSlot()).as("slot held").isTrue();
        }

        @Test
        void a_move_chosen_as_a_deadlock_victim_should_be_lost() throws Exception {
            final PipelineRow row = claimed();
            final Map<String, Object> before = moved();
            final Future<Boolean> move;
            try (SessionLock holder = new SessionLock(SessionLock.ROW_LOCK)) {
                holder.deferItsDeadlockCheck();
                move = moveWaitingOnALock(row);
                holder.awaitTheMoveWaitingOn("bulk_resulting_hearing");
                holder.take(SessionLock.SLOT_LOCK);
                assertThat(move.get(AT_MOST.toSeconds(), TimeUnit.SECONDS)).as("lost: the move waited first, so it"
                        + " is the session that finds the deadlock and is ended").isFalse();
            }

            assertThat(moved()).as("nothing written").isEqualTo(before);
            assertThat(holdsSlot()).as("slot held").isTrue();
        }

        @Test
        void a_slot_release_that_changes_no_slot_should_throw_and_roll_back() {
            final PipelineRow row = claimed();
            jdbc.sql("""
                            CREATE OR REPLACE FUNCTION expired_wait_it_skip_release() RETURNS trigger AS $$
                            BEGIN
                                RETURN CASE WHEN NEW.hearing_id IS NULL THEN NULL ELSE NEW END;
                            END $$ LANGUAGE plpgsql""").update();
            jdbc.sql("""
                            CREATE TRIGGER expired_wait_it_skip_release BEFORE UPDATE ON bulk_inflight
                            FOR EACH ROW EXECUTE FUNCTION expired_wait_it_skip_release()""").update();
            final Map<String, Object> before = moved();

            assertThatThrownBy(() -> store().moveToUnconfirmed(row.ref(), row.rowVersion(), row.claimToken()))
                    .isInstanceOf(IllegalStateException.class).hasMessage("A slot release changed 0 rows");

            assertThat(moved()).as("the row's write rolled back").isEqualTo(before);
            assertThat(holdsSlot()).as("slot held").isTrue();
        }

        @Test
        void a_statement_running_past_the_processing_deadline_should_be_lost() {
            final PipelineRow row = claimed(SHORT_DEADLINE);
            jdbc.sql("""
                            CREATE OR REPLACE FUNCTION expired_wait_it_slow_move() RETURNS trigger AS $$
                            BEGIN
                                IF NEW.status = 'UNCONFIRMED' THEN
                                    PERFORM pg_sleep(10);
                                END IF;
                                RETURN NEW;
                            END $$ LANGUAGE plpgsql""").update();
            jdbc.sql("""
                            CREATE TRIGGER expired_wait_it_slow_move BEFORE UPDATE ON bulk_resulting_hearing
                            FOR EACH ROW EXECUTE FUNCTION expired_wait_it_slow_move()""").update();

            assertLost(row.ref(), row.rowVersion(), row.claimToken());
        }

        @Test
        void a_processing_deadline_already_passed_with_the_claim_live_should_be_lost() {
            final PipelineRow row = claimed();
            jdbc.sql("UPDATE bulk_resulting_hearing SET claim_deadline_at = clock_timestamp() - interval '1 second'"
                    + " WHERE hearing_id = :h").param("h", hearing).update();
            final Map<String, Object> before = moved();

            assertThat(store().moveToUnconfirmed(row.ref(), row.rowVersion(), row.claimToken())).isFalse();

            assertThat(moved()).as("nothing written").isEqualTo(before);
            assertThat(holdsSlot()).isTrue();
        }

        /** Notes, at the move's compare-and-set, its idle limit, its lock_timeout and the time left to D. */
        private void noteTheBoundsAtTheCompareAndSet() {
            jdbc.sql("CREATE TABLE expired_wait_it_bounds (idle TEXT, lock_ms BIGINT, left_ms BIGINT)").update();
            jdbc.sql("""
                            CREATE OR REPLACE FUNCTION expired_wait_it_note_bounds() RETURNS trigger AS $$
                            BEGIN
                                IF NEW.status = 'UNCONFIRMED' THEN
                                    INSERT INTO expired_wait_it_bounds (idle, lock_ms, left_ms)
                                    VALUES (current_setting('idle_in_transaction_session_timeout'),
                                            (SELECT setting::bigint FROM pg_settings WHERE name = 'lock_timeout'),
                                            floor(extract(epoch FROM OLD.claim_deadline_at - clock_timestamp())
                                                  * 1000)::bigint);
                                END IF;
                                RETURN NEW;
                            END $$ LANGUAGE plpgsql""").update();
            jdbc.sql("""
                            CREATE TRIGGER expired_wait_it_bounds BEFORE UPDATE ON bulk_resulting_hearing
                            FOR EACH ROW EXECUTE FUNCTION expired_wait_it_note_bounds()""").update();
        }

        @Test
        void the_move_should_set_the_idle_limit_and_bound_each_statement_from_what_is_left_of_the_deadline() {
            final PipelineRow row = claimed();
            noteTheBoundsAtTheCompareAndSet();

            final boolean moved = pausingStore(Duration.ofSeconds(2), Duration.ofMillis(600))
                    .moveToUnconfirmed(row.ref(), row.rowVersion(), row.claimToken());

            assertThat(moved).as("the move committed").isTrue();
            final Map<String, Object> bounds = jdbc.sql("SELECT idle, lock_ms, left_ms FROM expired_wait_it_bounds")
                    .query().singleRow();
            assertThat(bounds.get("idle")).as("004's idle limit, set in the move's transaction").isEqualTo("2s");
            final long lockMillis = ((Number) bounds.get("lock_ms")).longValue();
            final long leftMillis = ((Number) bounds.get("left_ms")).longValue();
            assertThat(lockMillis).as("lock_timeout at the compare-and-set: what was left of D just before it, not"
                    + " the allowance of the move's first statement, 600 ms earlier").isPositive()
                    .isBetween(leftMillis - 1, leftMillis + 150);
        }

        /** Notes, at the move's slot release, its lock_timeout, its statement_timeout and the time. */
        private void noteTheBoundsAtTheSlotRelease() {
            jdbc.sql("""
                            CREATE TABLE expired_wait_it_release_bounds
                                (lock_ms BIGINT, statement_ms BIGINT, noted_at TIMESTAMPTZ)""").update();
            jdbc.sql("""
                            CREATE OR REPLACE FUNCTION expired_wait_it_note_release_bounds() RETURNS trigger AS $$
                            BEGIN
                                IF NEW.hearing_id IS NULL THEN
                                    INSERT INTO expired_wait_it_release_bounds (lock_ms, statement_ms, noted_at)
                                    VALUES ((SELECT setting::bigint FROM pg_settings WHERE name = 'lock_timeout'),
                                            (SELECT setting::bigint FROM pg_settings WHERE name = 'statement_timeout'),
                                            clock_timestamp());
                                END IF;
                                RETURN NEW;
                            END $$ LANGUAGE plpgsql""").update();
            jdbc.sql("""
                            CREATE TRIGGER expired_wait_it_release_bounds BEFORE UPDATE ON bulk_inflight
                            FOR EACH ROW EXECUTE FUNCTION expired_wait_it_note_release_bounds()""").update();
        }

        /** The noted bounds of the slot release: what was left of D just before it, plus the write reserve. */
        private void assertReleaseBoundedByTheDeadlinePlus(final Duration reserve, final PipelineRow row) {
            final Map<String, Object> bounds = jdbc.sql("""
                            SELECT lock_ms, statement_ms,
                                   floor(extract(epoch FROM CAST(:deadline AS timestamptz) - noted_at) * 1000)::bigint
                                       AS left_ms
                            FROM expired_wait_it_release_bounds""")
                    .param("deadline", row.claimDeadlineAt()).query().singleRow();
            final long allowed = ((Number) bounds.get("left_ms")).longValue() + reserve.toMillis();
            assertThat(((Number) bounds.get("lock_ms")).longValue())
                    .as("lock_timeout at the slot release: what was left of D, plus the write reserve")
                    .isBetween(allowed - 1, allowed + 500);
            assertThat(((Number) bounds.get("statement_ms")).longValue())
                    .as("statement_timeout at the slot release: what was left of D, plus the write reserve")
                    .isBetween(allowed - 1, allowed + 500);
        }

        @Test
        void the_slot_release_should_be_bounded_afresh_by_the_deadline_plus_the_write_reserve() {
            final PipelineRow row = claimed();
            noteTheBoundsAtTheSlotRelease();

            assertThat(store().moveToUnconfirmed(row.ref(), row.rowVersion(), row.claimToken()))
                    .as("the move committed").isTrue();

            assertReleaseBoundedByTheDeadlinePlus(RESERVE, row);
        }

        @Test
        void the_services_own_store_should_have_the_pipelines_write_reserve() {
            final PipelineRow row = claimed();
            noteTheBoundsAtTheSlotRelease();

            assertThat(contextStore.moveToUnconfirmed(row.ref(), row.rowVersion(), row.claimToken()))
                    .as("the move committed").isTrue();

            assertReleaseBoundedByTheDeadlinePlus(pipelineSettings.writeReserve(), row);
        }

        @Test
        void a_move_that_waited_on_its_slot_should_have_only_what_is_left_for_the_row_lock() throws Exception {
            final PipelineRow row = claimed(Duration.ofSeconds(6));
            final Future<Boolean> move;
            final boolean endedByTheDeadline;
            try (SessionLock rowHolder = new SessionLock(SessionLock.ROW_LOCK);
                 SessionLock slotHolder = new SessionLock(SessionLock.SLOT_LOCK)) {
                move = moveWaitingOnALock(row);
                slotHolder.awaitTheMoveWaitingOn("bulk_inflight");
                await().atMost(AT_MOST).until(() -> jdbc.sql("""
                                SELECT clock_timestamp() >= claim_deadline_at - interval '2 seconds'
                                FROM bulk_resulting_hearing WHERE hearing_id = :h""").param("h", hearing)
                        .query(Boolean.class).single());
                slotHolder.close();
                rowHolder.awaitTheMoveWaitingOn("bulk_resulting_hearing");
                assertThat(move.get(AT_MOST.toSeconds(), TimeUnit.SECONDS)).as("lost").isFalse();
                endedByTheDeadline = jdbc.sql("""
                                SELECT clock_timestamp() < claim_deadline_at + interval '1500 milliseconds'
                                FROM bulk_resulting_hearing WHERE hearing_id = :h""").param("h", hearing)
                        .query(Boolean.class).single();
            }

            assertThat(endedByTheDeadline).as("the row lock's wait ended by D, not 2 s before D plus a fresh"
                    + " allowance of the whole 6 s").isTrue();
            final Map<String, Object> after = moved();
            assertThat(after.get("status")).as("nothing written").isEqualTo(IN_PROGRESS);
            assertThat(after.get("row_version")).isEqualTo(row.rowVersion());
            assertThat(holdsSlot()).as("slot held").isTrue();
        }

        @Test
        void a_move_idle_past_the_idle_limit_between_statements_should_be_lost() {
            final PipelineRow row = claimed();
            final Map<String, Object> before = moved();

            final boolean moved = pausingStore(IDLE, Duration.ofMillis(1500))
                    .moveToUnconfirmed(row.ref(), row.rowVersion(), row.claimToken());

            assertThat(moved).as("lost: the server ended the idle session (25P03)").isFalse();
            assertThat(moved()).as("nothing written").isEqualTo(before);
            assertThat(holdsSlot()).as("slot held").isTrue();
        }

        @Test
        void a_row_whose_slot_changed_should_be_lost() {
            final PipelineRow row = claimed();
            jdbc.sql("UPDATE bulk_inflight SET bulk_id = NULL, hearing_id = NULL, taken_at = NULL WHERE hearing_id = :h")
                    .param("h", hearing).update();
            final Map<String, Object> before = moved();

            assertThat(store().moveToUnconfirmed(row.ref(), row.rowVersion(), row.claimToken())).isFalse();

            assertThat(moved()).as("nothing written").isEqualTo(before);
        }

        @Test
        void a_row_whose_slot_is_not_held_by_it_should_write_one_line_with_no_batch_id() {
            final PipelineRow row = claimed();
            jdbc.sql("UPDATE bulk_inflight SET bulk_id = NULL, hearing_id = NULL, taken_at = NULL WHERE hearing_id = :h")
                    .param("h", hearing).update();

            final List<String> lines = CapturedLogs.during(
                    () -> store().moveToUnconfirmed(row.ref(), row.rowVersion(), row.claimToken()));

            final List<String> notHeld = lines.stream().filter(line -> line.contains("slot")
                    && line.contains("not held")).toList();
            assertThat(notHeld).as("one line for a row whose slot is not held by it").hasSize(1);
            assertThat(notHeld.getFirst()).as("the hearing named, never the batch").contains(hearing.toString())
                    .doesNotContain(BULK.toString());
        }

        @Test
        void a_row_with_no_slot_should_be_moved_with_no_slot_freed() {
            final PipelineRow row = claimed();
            jdbc.sql("UPDATE bulk_inflight SET bulk_id = NULL, hearing_id = NULL, taken_at = NULL WHERE hearing_id = :h")
                    .param("h", hearing).update();
            jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = NULL WHERE hearing_id = :h").param("h", hearing)
                    .update();
            final int taken = jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL")
                    .query(Integer.class).single();

            final boolean moved = store().moveToUnconfirmed(row.ref(), row.rowVersion(), row.claimToken());

            assertThat(status()).as("expected UNCONFIRMED").isEqualTo(UNCONFIRMED);
            assertThat(moved).as("the move committed").isTrue();
            assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                    .single()).as("no slot touched").isEqualTo(taken);
        }
    }

    @Nested
    @DisplayName("The move's own transaction, called inside a caller's transaction")
    class OwnTransaction {

        private PipelineRow claimed() {
            seed("DRAFT_SENT", "command_correlation_id = '" + PipelineRows.saveId(hearing) + "'");
            final List<PipelineRow> claimed = rows(DEADLINE).claim("expired-wait-it", 1, Set.of(BULK));
            assertThat(claimed).hasSize(1);
            return claimed.getFirst();
        }

        @Test
        void a_committed_move_should_stay_committed_when_the_callers_transaction_rolls_back() {
            final PipelineRow row = claimed();
            final AtomicInteger answers = new AtomicInteger();

            new TransactionTemplate(transactionManager).executeWithoutResult(outer -> {
                if (contextStore.moveToUnconfirmed(row.ref(), row.rowVersion(), row.claimToken())) {
                    answers.incrementAndGet();
                }
                outer.setRollbackOnly();
            });

            assertThat(answers).as("the move answered true").hasValue(1);
            assertThat(status()).as("true means committed, in a transaction of its own").isEqualTo(UNCONFIRMED);
            assertThat(holdsSlot()).as("the slot free").isFalse();
        }

        @Test
        void a_lost_move_should_not_mark_the_callers_transaction_rollback_only() {
            final PipelineRow row = claimed();
            final Map<String, Object> before = moved();
            final AtomicInteger answers = new AtomicInteger();

            assertThatCode(() -> new TransactionTemplate(transactionManager).executeWithoutResult(outer -> {
                if (!contextStore.moveToUnconfirmed(row.ref(), row.rowVersion() - 1, row.claimToken())) {
                    answers.incrementAndGet();
                }
            })).as("the caller's transaction commits").doesNotThrowAnyException();

            assertThat(answers).as("the move answered false").hasValue(1);
            assertThat(moved()).as("nothing written").isEqualTo(before);
        }
    }

    @Test
    @DisplayName("The move makes no reconcile observer call: the store is given none")
    void the_move_should_have_no_reconcile_observer() {
        for (final Constructor<?> constructor : JdbcReconcileStore.class.getConstructors()) {
            assertThat(constructor.getParameterTypes()).as("no ReconcileObserver given")
                    .doesNotContain(ReconcileObserver.class);
        }
        assertThat(Arrays.stream(JdbcReconcileStore.class.getDeclaredFields()).map(Field::getType))
                .as("no ReconcileObserver held").doesNotContain(ReconcileObserver.class);
    }

    // ---- doubles ----

    /** A committed move to UNCONFIRMED, as 004's hook was told of it, and when. */
    private record Unconfirmed(StatusChange change, Instant at) {
    }

    /**
     * One call of the move: the version the worker held, the row's updated_at and next_attempt_at (the last
     * send's record time plus the event wait, on the database clock) just before, and the answer.
     */
    private record MoveCall(int rowVersion, Instant updatedBefore, Instant dueBefore, boolean moved) {
    }

    /** 004's hook, recording the moves, repeats, uncertain sends and lost writes. */
    private static final class RecordingObserver implements PipelineObserver {

        private final List<Unconfirmed> unconfirmed = new CopyOnWriteArrayList<>();
        private final AtomicInteger repeats = new AtomicInteger();
        private final AtomicInteger uncertain = new AtomicInteger();
        private final AtomicInteger lost = new AtomicInteger();

        @Override
        public void movedToUnconfirmed(final StatusChange change) {
            unconfirmed.add(new Unconfirmed(change, Instant.now()));
        }

        @Override
        public void attendanceRepeated() {
            repeats.incrementAndGet();
        }

        @Override
        public void commandUncertain(final String step) {
            uncertain.incrementAndGet();
        }

        @Override
        public void writeLost() {
            lost.incrementAndGet();
        }
    }

    /** 006's move, noting each call. */
    private final class WatchedMove implements UnconfirmedMove {

        private final JdbcReconcileStore store;

        WatchedMove(final JdbcReconcileStore store) {
            this.store = store;
        }

        @Override
        public boolean moveToUnconfirmed(final HearingRowRef row, final int rowVersion, final UUID claimToken) {
            final Map<String, Object> before = jdbc.sql("""
                            SELECT updated_at, next_attempt_at FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                    .param("h", row.hearingId()).query().singleRow();
            final boolean moved = store.moveToUnconfirmed(row, rowVersion, claimToken);
            moves.add(new MoveCall(rowVersion, instant(before.get("updated_at")), instant(before.get("next_attempt_at")),
                    moved));
            return moved;
        }
    }

    /** Holds one of the hearing's locks in a session of its own, so that a move started meanwhile waits on it. */
    private final class SessionLock implements AutoCloseable {

        private static final String SLOT_LOCK = "SELECT 1 FROM bulk_inflight WHERE hearing_id = ? FOR UPDATE";
        private static final String ROW_LOCK = "SELECT 1 FROM bulk_resulting_hearing WHERE hearing_id = ? FOR UPDATE";

        private final Connection connection;

        SessionLock(final String lock) throws SQLException {
            connection = dataSource.getConnection();
            connection.setAutoCommit(false);
            take(lock);
        }

        /** Takes a further lock of the hearing in the same session, waiting for it if need be. */
        void take(final String lock) throws SQLException {
            try (PreparedStatement statement = connection.prepareStatement(lock)) {
                statement.setObject(1, hearing);
                statement.executeQuery().close();
            }
        }

        /**
         * Sets the holder's own {@code deadlock_timeout} to 60 s for its transaction, well past the move's 1 s,
         * so that in a deadlock the move's check always runs first and the move is always the victim.
         */
        void deferItsDeadlockCheck() throws SQLException {
            try (PreparedStatement statement = connection.prepareStatement("SET LOCAL deadlock_timeout = '60s'")) {
                statement.execute();
            }
        }

        /** Waits until another session waits on a lock in its locking read of the table. */
        void awaitTheMoveWaitingOn(final String table) {
            await().atMost(AT_MOST).until(() -> jdbc.sql("""
                            SELECT count(*) FROM pg_stat_activity
                            WHERE pid <> pg_backend_pid() AND wait_event_type = 'Lock'
                              AND query LIKE '%FROM ' || :table || '%FOR UPDATE%'""").param("table", table)
                    .query(Integer.class).single() == 1);
        }

        /** Runs one update of the hearing's row in the holder's session, then commits, releasing its locks. */
        void commitAfter(final String sql) throws SQLException {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setObject(1, hearing);
                assertThat(statement.executeUpdate()).as("the test's own update").isEqualTo(1);
            }
            connection.commit();
        }

        /** Rolls back and closes the session, releasing its locks; a second close does nothing. */
        @Override
        public void close() throws SQLException {
            if (!connection.isClosed()) {
                connection.rollback();
                connection.close();
            }
        }
    }

    /** Holds the hearing row's lock in a session of its own, from the rule's decision until past the deadline. */
    private final class RowLockHolder {

        private Connection connection;
        private boolean claimLiveAtRelease;

        void lock() {
            try {
                connection = dataSource.getConnection();
                connection.setAutoCommit(false);
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT 1 FROM bulk_resulting_hearing WHERE hearing_id = ? FOR UPDATE")) {
                    statement.setObject(1, hearing);
                    statement.executeQuery().close();
                }
            } catch (final SQLException failed) {
                throw new IllegalStateException("The test could not lock the row", failed);
            }
        }

        void releaseOncePastTheDeadline() throws SQLException {
            if (connection != null) {
                await().atMost(AT_MOST).until(() -> jdbc.sql("""
                                SELECT clock_timestamp() > claim_deadline_at FROM bulk_resulting_hearing
                                WHERE hearing_id = :h""").param("h", hearing).query(Boolean.class).single());
                claimLiveAtRelease = jdbc.sql("""
                                SELECT claim_expires_at > clock_timestamp() FROM bulk_resulting_hearing
                                WHERE hearing_id = :h""").param("h", hearing).query(Boolean.class).single();
                connection.rollback();
                connection.close();
            }
        }
    }
}

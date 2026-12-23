package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D1;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D2;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.DAY;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.USER;

import com.github.benmanes.caffeine.cache.Ticker;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcBatches;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcDraftOwners;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcHearingRows;
import uk.gov.hmcts.cp.bulkresulting.cp.GuardedCommandClient;
import uk.gov.hmcts.cp.bulkresulting.cp.HearingCommandClient;
import uk.gov.hmcts.cp.bulkresulting.cp.NotepadDefinitionsClient;
import uk.gov.hmcts.cp.bulkresulting.pipeline.AttendanceCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Backoff;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CallResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.FinalOutcome;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PermissionSweep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineWorker;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SaveCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SendWindow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.UnreachableUnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.WaitAgainExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitDecision;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingCommands;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 004 User Story 5 (scenarios 1, 2 and 4 to 8; SC-004) against a real PostgreSQL and hearing's commands
 * stubbed by WireMock: crashes, stalls and slow calls while a claim is held. The transaction bounds
 * (plan.md, Transaction bounds): every transaction run under a claim is bounded from the claim's
 * processing deadline D, by the worker's monotonic clock before each statement and by
 * {@code lock_timeout} and {@code statement_timeout} computed by the server from D and
 * {@code clock_timestamp()}: D less the write reserve up to the fenced compare-and-set, D plus it
 * after; a worker paused past the idle limit has its session ended with nothing written. The worker
 * end to end ({@link PipelineWorker}, {@link GuardedCommandClient}, PostgreSQL): instances stopped
 * either side of the restart window, stalled workers, a send close to D, uncertain and not-sent
 * results, the budget ending between (b) and the pre-send check, a rolling deploy over three instances
 * and a request held between the write guard and its first body byte. Each "instance" is a row store
 * and worker of its own over the one database. Outcomes are written as 005 and 006 would (row
 * contract). Every scenario is run for the save, the attendance and the share; reference data's result
 * definitions, read before the save, are stubbed at the same WireMock. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = "bulkresulting.pipeline.poll-interval=1h")
class FaultIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());

    private static final String WITHDRAWN_DETAIL = "step=read;dependency=usersgroups;failure=permission-withdrawn";
    private static final String COMMANDS_PATH = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Duration CONNECT = Duration.ofMillis(500);
    private static final Duration READ = Duration.ofSeconds(2);
    private static final Duration RESERVE = Duration.ofSeconds(1);
    private static final Duration IDLE = Duration.ofMillis(500);
    private static final Duration DEADLINE = Duration.ofSeconds(60);
    private static final Duration CLAIM_LENGTH = Duration.ofMinutes(2);
    private static final Duration SEND_WINDOW = Duration.ofSeconds(5);
    private static final Duration EVENT_WAIT = Duration.ofSeconds(60);
    private static final Backoff BACKOFF = new Backoff(List.of(Duration.ofSeconds(5), Duration.ofSeconds(10),
            Duration.ofSeconds(20), Duration.ofSeconds(40)), Duration.ofMinutes(2), Duration.ofMinutes(15));
    /** 004's default: an expired wait waits again. */
    private static final ExpiredWaitRule WAIT = new WaitAgainExpiredWaitRule();
    /** An attendance repeated once, as 006's rule does: REPEAT while the id's repeat is unused, then WAIT. */
    private static final ExpiredWaitRule ONE_REPEAT = (step, id, marker) -> marker == null
            ? ExpiredWaitDecision.REPEAT : ExpiredWaitDecision.WAIT;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ReadStep readStep;

    private final UUID hearing = UUID.randomUUID();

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
        PipelineRows.row(jdbc, hearing, "PENDING", null, "");
    }

    @AfterEach
    void dropSlowRelease() {
        jdbc.sql("DROP TRIGGER IF EXISTS fault_it_slow_release ON bulk_inflight").update();
        jdbc.sql("DROP FUNCTION IF EXISTS fault_it_slow_release()").update();
    }

    /**
     * A row store whose claims carry a short processing deadline.
     *
     * @param deadline     the processing deadline
     * @param writeReserve the write reserve
     * @param idleLimit    the idle limit
     * @return the store
     */
    private FaultyRows store(final Duration deadline, final Duration writeReserve, final Duration idleLimit) {
        return store(CLAIM_LENGTH, deadline, writeReserve, idleLimit);
    }

    private FaultyRows store(final Duration claim, final Duration deadline, final Duration writeReserve,
                             final Duration idleLimit) {
        return new FaultyRows(new JdbcHearingRows.Settings(claim, deadline, Duration.ofMinutes(15), writeReserve,
                idleLimit, 10));
    }

    /** An instance's store with the worker suites' timings. */
    private FaultyRows instance() {
        return store(DEADLINE, RESERVE, IDLE);
    }

    private PipelineRow claim(final JdbcHearingRows rows) {
        return claim(rows, "fault-it");
    }

    private static PipelineRow claim(final JdbcHearingRows rows, final String owner) {
        final List<PipelineRow> claimed = rows.claim(owner, 1, Set.of(BULK));
        assertThat(claimed).hasSize(1);
        return claimed.getFirst();
    }

    private Map<String, Object> stored() {
        return stored(hearing);
    }

    private Map<String, Object> stored(final UUID hearingId) {
        return PipelineRows.read(jdbc, hearingId);
    }

    private boolean holdsSlot() {
        return jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id = :h").param("h", hearing)
                .query(Integer.class).single() == 1;
    }

    /**
     * Makes the slot release, the first statement after a final move's compare-and-set, take the
     * given time: a test-only trigger, dropped after each test.
     */
    private void slowSlotRelease(final Duration sleep) {
        jdbc.sql("""
                        CREATE OR REPLACE FUNCTION fault_it_slow_release() RETURNS trigger AS $$
                        BEGIN
                            PERFORM pg_sleep(%s);
                            RETURN NEW;
                        END $$ LANGUAGE plpgsql""".formatted(sleep.toMillis() / 1000.0)).update();
        jdbc.sql("""
                        CREATE TRIGGER fault_it_slow_release BEFORE UPDATE ON bulk_inflight FOR EACH ROW
                        WHEN (OLD.hearing_id IS NOT NULL AND NEW.hearing_id IS NULL)
                        EXECUTE FUNCTION fault_it_slow_release()""").update();
    }

    /** A worker over the given instance's store, with the suite's timings. */
    private PipelineWorker worker(final HearingRows rows, final HearingCommands commands, final ExpiredWaitRule rule) {
        return worker(rows, commands, rule, SEND_WINDOW);
    }

    private PipelineWorker worker(final HearingRows rows, final HearingCommands commands, final ExpiredWaitRule rule,
                                  final Duration sendWindow) {
        return worker(rows, commands, rule, sendWindow, BACKOFF);
    }

    private PipelineWorker worker(final HearingRows rows, final HearingCommands commands, final ExpiredWaitRule rule,
                                  final Duration sendWindow, final Backoff backoff) {
        return new PipelineWorker(rows, commands, new JdbcBatches(jdbc), new NotepadDefinitionsClient(
                Loopback.baseUrl(WIREMOCK), CONNECT, READ, new NoOpCallObserver(), backoff.budget(),
                Ticker.systemTicker(), 10), readStep, new PermissionSweep(rows), rule,
                new UnreachableUnconfirmedMove(), new PipelineWorker.Settings(EVENT_WAIT, sendWindow,
                        CONNECT.plus(READ), RESERVE, IDLE, backoff), new NoOpPipelineObserver(), Clock.systemUTC());
    }

    /** Hearing's commands, at WireMock. */
    private static HearingCommandClient commands() {
        return commandsAt(Loopback.baseUrl(WIREMOCK));
    }

    private static HearingCommandClient commandsAt(final String baseUrl) {
        return new HearingCommandClient(baseUrl, CONNECT, READ);
    }

    /** A loopback port nothing listens on: every connection is refused before any byte is written. */
    private static String refusingBaseUrl() throws IOException {
        final int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        return Loopback.baseUrl(port);
    }

    private static List<LoggedRequest> commandsSent() {
        final List<LoggedRequest> sent = new ArrayList<>(
                WIREMOCK.findAll(postRequestedFor(urlPathMatching(COMMANDS_PATH + "(/.*)?"))));
        sent.sort(Comparator.comparing(LoggedRequest::getLoggedDate));
        return sent;
    }

    private static List<String> idsSent() {
        return commandsSent().stream().map(request -> request.getHeader("CPPCLIENTCORRELATIONID")).toList();
    }

    /** Re-seeds the suite's hearing at the step its next command starts from, its re-check passed. */
    private void seed(final String step, final String extra) {
        PipelineRows.clear(jdbc);
        PipelineRows.batch(jdbc, "NOT_PRESENT");
        PipelineRows.row(jdbc, hearing, "IN_PROGRESS", step,
                "recheck_passed_at = now()" + (extra.isEmpty() ? "" : ", " + extra));
    }

    /** Seeds the suite's hearing for the command. */
    private void seed(final Command command) {
        seed(command.fromStep, command.extra(hearing));
    }

    /** The row's due time passed and any claim expired, as when a stopped instance's claim runs out. */
    private void expireClaimAndMakeDue() {
        jdbc.sql("""
                        UPDATE bulk_resulting_hearing
                           SET next_attempt_at = now() - interval '1 second',
                               claim_deadline_at = CASE WHEN claim_token IS NULL THEN NULL
                                                        ELSE now() - interval '2 seconds' END,
                               claim_expires_at = CASE WHEN claim_token IS NULL THEN NULL
                                                       ELSE now() - interval '1 second' END
                         WHERE hearing_id = :h""").param("h", hearing).update();
    }

    /** 005's "Attendance confirmed for D" (row contract): due now, its claim cleared. */
    private void confirmedAsFiveRecordsIt(final UUID defendant) {
        jdbc.sql("""
                        UPDATE bulk_resulting_hearing
                           SET confirmed_defendant_ids = array_append(confirmed_defendant_ids, :d),
                               pending_defendant_id = NULL, attempts = 0, step_started_at = NULL,
                               failure_code = NULL, failure_detail = NULL, next_attempt_at = now() - interval '1 second',
                               claim_owner = NULL, claim_token = NULL, claim_expires_at = NULL, claim_deadline_at = NULL,
                               row_version = row_version + 1, updated_at = now()
                         WHERE hearing_id = :h""").param("d", defendant).param("h", hearing).update();
    }

    /** A final status written as 005 or 006 writes it (row contract): the slot released, the claim cleared. */
    private void settledAs(final String status) {
        jdbc.sql("UPDATE bulk_inflight SET bulk_id = NULL, hearing_id = NULL, taken_at = NULL WHERE hearing_id = :h")
                .param("h", hearing).update();
        jdbc.sql("""
                        UPDATE bulk_resulting_hearing
                           SET status = :s, failure_code = NULL, failure_detail = NULL, next_attempt_at = NULL,
                               inflight_slot = NULL, claim_owner = NULL, claim_token = NULL, claim_expires_at = NULL,
                               claim_deadline_at = NULL, row_version = row_version + 1, updated_at = now()
                         WHERE hearing_id = :h""").param("s", status).param("h", hearing).update();
    }

    /** The command a row sends next, seeded at the step it starts from. */
    enum Command {
        /** The save, from a row the read step recorded at READ (L = 0). */
        SAVE("READ", "DRAFT_SENT", "save"),
        /** D1's attendance, from DRAFT_SAVED. */
        ATTENDANCE("DRAFT_SAVED", "ATTENDANCE_SENT", "att"),
        /** The share, every attendance confirmed. */
        SHARE("ATTENDANCE_SENT", "SHARE_SENT", "share");

        private final String fromStep;
        private final String sentStep;
        private final String detailStep;

        Command(final String fromStep, final String sentStep, final String detailStep) {
            this.fromStep = fromStep;
            this.sentStep = sentStep;
            this.detailStep = detailStep;
        }

        String id(final UUID hearingId) {
            return switch (this) {
                case SAVE -> PipelineRows.saveId(hearingId);
                case ATTENDANCE -> PipelineRows.attendanceId(hearingId, D1);
                case SHARE -> PipelineRows.shareId(hearingId);
            };
        }

        String extra(final UUID hearingId) {
            return this == SHARE ? confirmedBoth() + ", command_correlation_id = '"
                    + PipelineRows.attendanceId(hearingId, D2) + "'" : "";
        }

        /** The seed of a retry: this command's id current. */
        String retryExtra(final UUID hearingId) {
            return (this == SHARE ? confirmedBoth() + ", " : "") + "command_correlation_id = '" + id(hearingId)
                    + "'";
        }

        private static String confirmedBoth() {
            return "confirmed_defendant_ids = ARRAY['" + D1 + "', '" + D2 + "']::uuid[]";
        }
    }

    /** A retry of the command: its id current, one try shown not sent, its budget ending in two seconds. */
    private void seedRetryEndingSoon(final Command command) {
        seed(command.fromStep, command.retryExtra(hearing) + ", attempts = 1,"
                + " step_started_at = now() - interval '15 minutes' + interval '2 seconds'");
    }

    private void awaitBudgetSpent() {
        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql("""
                        SELECT clock_timestamp() >= step_started_at + interval '15 minutes'
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query(Boolean.class).single());
    }

    /** A final move or the permission sweep, with the status it moves the row to. */
    private record FinalMove(BiFunction<JdbcHearingRows, PipelineRow, Object> move, Object made, String toStatus) {
    }

    static Stream<Arguments> finalMoves() {
        return Stream.of(
                Arguments.of(Named.of("finish", new FinalMove((rows, row) -> rows.finish(row, row.rowVersion(),
                        FinalOutcome.DEPENDENCY_UNAVAILABLE, null), true, "TECHNICAL_FAILURE"))),
                Arguments.of(Named.of("finishShared", new FinalMove((rows, row) -> rows.finishShared(row,
                        row.rowVersion(), USER, LocalDate.of(2026, 12, 1)), true, "SHARED_ELSEWHERE"))),
                Arguments.of(Named.of("finishSuccess", new FinalMove((rows, row) -> rows.finishSuccess(row,
                        row.rowVersion(), LocalDate.of(2026, 12, 1)), true, "SUCCESS"))),
                Arguments.of(Named.of("withdrawPermission", new FinalMove((rows, row) -> rows.withdrawPermission(row,
                        WITHDRAWN_DETAIL), 1, "NOT_ELIGIBLE"))));
    }

    /** An instance stopping at the point the test chose: thrown out of its run, so nothing after it happens. */
    private static final class InstanceStopped extends RuntimeException {

        private static final long serialVersionUID = 1L;

        InstanceStopped() {
            super("The instance stopped", null, false, false);
        }
    }

    /**
     * One instance's row store, with the test's faults: a pause at a {@link JdbcHearingRows.PausePoint}
     * (the store's test-only hook), and work run just before the pre-send check.
     */
    private final class FaultyRows extends JdbcHearingRows {

        private final AtomicBoolean paused = new AtomicBoolean();
        private volatile PausePoint pausePoint;
        private volatile Duration pause = Duration.ZERO;
        private volatile Runnable preSendWork = () -> {};

        FaultyRows(final Settings settings) {
            super(jdbc, new TransactionTemplate(transactionManager), settings, new NoOpPipelineObserver(),
                    new JdbcDraftOwners(jdbc));
        }

        /** Stalls the worker once, at the given point, for the given time. */
        void pauseOnceAt(final PausePoint point, final Duration length) {
            pause = length;
            pausePoint = point;
        }

        boolean pausedOnce() {
            return paused.get();
        }

        void beforePreSend(final Runnable work) {
            preSendWork = work;
        }

        @Override
        protected void pauseAt(final PausePoint point) {
            if (point == pausePoint && paused.compareAndSet(false, true)) {
                stall(pause);
            }
        }

        @Override
        public boolean mayStillSend(final PipelineRow row, final int version, final boolean retry,
                                    final Duration timeLeftNeeded) {
            preSendWork.run();
            return super.mayStillSend(row, version, retry, timeLeftNeeded);
        }
    }

    private static void stall(final Duration length) {
        try {
            TimeUnit.MILLISECONDS.sleep(length.toMillis());
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The stall was interrupted", interrupted);
        }
    }

    /** Hearing's commands with work run around each call: an instance stopping, or a write by another. */
    private record AroundCommands(HearingCommands delegate, Runnable before, Supplier<CallResult> after)
            implements HearingCommands {

        @Override
        public CallResult attendance(final AttendanceCommand command, final SendWindow window) {
            before.run();
            final CallResult result = delegate.attendance(command, window);
            return after == null ? result : after.get();
        }

        @Override
        public CallResult share(final ShareCommand command, final SendWindow window) {
            before.run();
            final CallResult result = delegate.share(command, window);
            return after == null ? result : after.get();
        }

        @Override
        public CallResult save(final SaveCommand command, final SendWindow window) {
            before.run();
            final CallResult result = delegate.save(command, window);
            return after == null ? result : after.get();
        }
    }

    /**
     * The guarded transport, holding a request that has passed the write guard before its first body
     * byte (the transport's test-only hook) until the test releases it: an instance that froze while
     * sending (User Story 5 scenario 8).
     */
    private static final class HoldingTransport extends GuardedCommandClient {

        private final CountDownLatch held = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private volatile long heldAt;

        HoldingTransport() {
            super(CONNECT, Duration.ofSeconds(10), new NoOpCallObserver());
        }

        @Override
        protected void afterGuard() {
            heldAt = System.nanoTime();
            held.countDown();
            try {
                if (!released.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("The held request was never released");
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("The held request was interrupted", interrupted);
            }
        }

        boolean awaitHeld() throws InterruptedException {
            return held.await(5, TimeUnit.SECONDS);
        }

        boolean heldLongerThan(final Duration length) {
            return System.nanoTime() - heldAt > length.toNanos();
        }

        void release() {
            released.countDown();
        }
    }

    @Nested
    @DisplayName("Transaction bounds (plan.md)")
    class TransactionBounds {

        @ParameterizedTest
        @MethodSource("uk.gov.hmcts.cp.bulkresulting.integration.FaultIT#finalMoves")
        void a_lock_wait_that_would_outlast_the_deadline_should_end_by_the_allowance(final FinalMove move)
                throws SQLException {
            final JdbcHearingRows rows = store(Duration.ofSeconds(6), Duration.ofSeconds(5), Duration.ofMillis(500));
            final PipelineRow row = claim(rows);
            final long claimed = System.nanoTime();
            final Map<String, Object> before = stored();

            try (Connection holder = dataSource.getConnection()) {
                holder.setAutoCommit(false);
                try (PreparedStatement lock = holder.prepareStatement(
                        "SELECT bulk_id FROM bulk_resulting WHERE bulk_id = ? FOR UPDATE")) {
                    lock.setObject(1, BULK);
                    lock.executeQuery().close();
                }
                assertThatThrownBy(() -> move.move().apply(rows, row))
                        .as("lock_timeout and statement_timeout share the allowance; either may end the wait")
                        .isInstanceOfAny(PessimisticLockingFailureException.class, QueryTimeoutException.class);
                holder.rollback();
            }

            assertThat(Duration.ofNanos(System.nanoTime() - claimed))
                    .as("the wait ends at D less the write reserve, 1 s after the claim, not a whole write reserve (5 s)")
                    .isLessThan(Duration.ofMillis(3500));
            assertThat(stored()).isEqualTo(before);
            assertThat(holdsSlot()).isTrue();
        }

        @ParameterizedTest
        @MethodSource("uk.gov.hmcts.cp.bulkresulting.integration.FaultIT#finalMoves")
        void a_final_move_whose_slot_lock_waits_should_end_by_the_allowance(final FinalMove move)
                throws SQLException {
            final JdbcHearingRows rows = store(Duration.ofSeconds(6), Duration.ofSeconds(5), Duration.ofMillis(500));
            final PipelineRow row = claim(rows);
            final long claimed = System.nanoTime();
            final Map<String, Object> before = stored();

            try (Connection holder = dataSource.getConnection()) {
                holder.setAutoCommit(false);
                try (PreparedStatement lock = holder.prepareStatement(
                        "SELECT token_id FROM bulk_inflight WHERE hearing_id = ? FOR UPDATE")) {
                    lock.setObject(1, hearing);
                    lock.executeQuery().close();
                }
                assertThatThrownBy(() -> move.move().apply(rows, row))
                        .as("the slot lock comes after the batch lock, under the same allowance")
                        .isInstanceOfAny(PessimisticLockingFailureException.class, QueryTimeoutException.class);
                holder.rollback();
            }

            assertThat(Duration.ofNanos(System.nanoTime() - claimed))
                    .as("the wait ends at D less the write reserve, 1 s after the claim").isLessThan(Duration.ofMillis(3500));
            assertThat(stored()).isEqualTo(before);
            assertThat(holdsSlot()).isTrue();
        }

        @ParameterizedTest
        @MethodSource("uk.gov.hmcts.cp.bulkresulting.integration.FaultIT#finalMoves")
        void a_statement_after_the_compare_and_set_should_run_past_D_less_the_write_reserve(final FinalMove move) {
            final JdbcHearingRows rows = store(Duration.ofSeconds(2), Duration.ofMillis(1500), Duration.ofSeconds(5));
            final PipelineRow row = claim(rows);
            slowSlotRelease(Duration.ofMillis(1500));

            assertThat(move.move().apply(rows, row))
                    .as("the slot release ends about 1.5 s after the claim: past D less the reserve (0.5 s),"
                            + " within D plus it (3.5 s)")
                    .isEqualTo(move.made());
            assertThat(stored()).containsEntry("status", move.toStatus()).containsEntry("unclaimed", true);
            assertThat(holdsSlot()).isFalse();
        }

        @ParameterizedTest
        @MethodSource("uk.gov.hmcts.cp.bulkresulting.integration.FaultIT#finalMoves")
        void a_statement_after_the_compare_and_set_past_D_plus_the_write_reserve_should_roll_back(
                final FinalMove move) {
            final JdbcHearingRows rows = store(Duration.ofSeconds(2), Duration.ofMillis(1500), Duration.ofSeconds(5));
            final PipelineRow row = claim(rows);
            final long claimed = System.nanoTime();
            final Map<String, Object> before = stored();
            slowSlotRelease(Duration.ofSeconds(10));

            assertThatThrownBy(() -> move.move().apply(rows, row))
                    .as("statement_timeout ends the slot release at D plus the write reserve")
                    .isInstanceOf(QueryTimeoutException.class);

            assertThat(Duration.ofNanos(System.nanoTime() - claimed))
                    .as("cut at D plus the reserve (3.5 s), not left to run 10 s").isLessThan(Duration.ofSeconds(7));
            assertThat(stored()).as("the compare-and-set rolled back with the release").isEqualTo(before);
            assertThat(holdsSlot()).isTrue();
        }

        @ParameterizedTest
        @MethodSource("uk.gov.hmcts.cp.bulkresulting.integration.FaultIT#finalMoves")
        void a_worker_paused_after_its_set_config_past_the_idle_limit_should_have_its_session_ended_with_nothing_written(
                final FinalMove move) {
            final FaultyRows rows = store(DEADLINE, RESERVE, Duration.ofMillis(300));
            final PipelineRow row = claim(rows);
            final Map<String, Object> before = stored();
            rows.pauseOnceAt(JdbcHearingRows.PausePoint.AFTER_SET_CONFIG, Duration.ofMillis(1500));

            assertThatThrownBy(() -> move.move().apply(rows, row))
                    .as("the server ended the idle session: the next statement finds it gone")
                    .isInstanceOfAny(DataAccessException.class, TransactionException.class);

            assertThat(rows.pausedOnce()).isTrue();
            assertThat(stored()).isEqualTo(before);
            assertThat(holdsSlot()).isTrue();
        }

        @ParameterizedTest
        @MethodSource("uk.gov.hmcts.cp.bulkresulting.integration.FaultIT#finalMoves")
        void a_worker_paused_after_the_compare_and_set_past_the_idle_limit_should_have_the_compare_and_set_undone(
                final FinalMove move) {
            final FaultyRows rows = store(DEADLINE, RESERVE, Duration.ofMillis(300));
            final PipelineRow row = claim(rows);
            final Map<String, Object> before = stored();
            rows.pauseOnceAt(JdbcHearingRows.PausePoint.AFTER_COMPARE_AND_SET, Duration.ofMillis(1500));

            assertThatThrownBy(() -> move.move().apply(rows, row))
                    .as("the server ended the idle session before the slot release")
                    .isInstanceOfAny(DataAccessException.class, TransactionException.class);

            assertThat(rows.pausedOnce()).isTrue();
            assertThat(stored()).as("the compare-and-set rolled back with the session").isEqualTo(before);
            assertThat(holdsSlot()).isTrue();
        }

        static Stream<Arguments> underClaim() {
            final LocalDate day = LocalDate.of(2026, 12, 1);
            return Stream.of(
                    lost("recordAttendanceSent", (rows, row) -> rows.recordAttendanceSent(row, "c-1", D1,
                            Duration.ofSeconds(30)), Optional.empty()),
                    lost("recordRepeatSent", (rows, row) -> rows.recordRepeatSent(row, Duration.ofSeconds(30)),
                            Optional.empty()),
                    lost("recordSaveSent", (rows, row) -> rows.recordSaveSent(row, "c-save",
                            Duration.ofSeconds(30)), Optional.empty()),
                    lost("recordShareSent", (rows, row) -> rows.recordShareSent(row, "c-share",
                            Duration.ofSeconds(30)), Optional.empty()),
                    lost("mayStillSend", (rows, row) -> rows.mayStillSend(row, row.rowVersion(), false,
                            Duration.ofSeconds(1)), false),
                    lost("release", (rows, row) -> rows.release(row, row.rowVersion()), false),
                    lost("waitAgain", (rows, row) -> rows.waitAgain(row, Duration.ofSeconds(5)), false),
                    lost("rollBackNotSent", (rows, row) -> rows.rollBackNotSent(row, row.rowVersion(),
                            Duration.ofSeconds(5), Duration.ofMinutes(15), "failure=send-window"), false),
                    lost("finish", (rows, row) -> rows.finish(row, row.rowVersion(), FinalOutcome.DEPENDENCY_UNAVAILABLE,
                            null), false),
                    lost("finishShared", (rows, row) -> rows.finishShared(row, row.rowVersion(), USER, day), false),
                    lost("finishSuccess", (rows, row) -> rows.finishSuccess(row, row.rowVersion(), day), false),
                    lost("withdrawPermission", (rows, row) -> rows.withdrawPermission(row, WITHDRAWN_DETAIL), 0),
                    lost("recordRead", (rows, row) -> rows.recordRead(row, 1, new ReadTargets(List.of())), false),
                    lost("backOff", (rows, row) -> rows.backOff(row, Duration.ofSeconds(5), Duration.ofMinutes(15),
                            "failure=timeout", true), false));
        }

        private static Arguments lost(final String name, final BiFunction<JdbcHearingRows, PipelineRow, Object> write,
                                      final Object lostAnswer) {
            return Arguments.of(Named.of(name, write), lostAnswer);
        }

        @ParameterizedTest
        @MethodSource("underClaim")
        void a_transaction_with_no_time_left_on_the_monotonic_clock_should_not_start(
                final BiFunction<JdbcHearingRows, PipelineRow, Object> write, final Object lostAnswer)
                throws InterruptedException {
            final JdbcHearingRows rows = store(Duration.ofMillis(1500), Duration.ofMillis(1000), Duration.ofMillis(200));
            final PipelineRow row = claim(rows);
            final Map<String, Object> before = stored();
            TimeUnit.MILLISECONDS.sleep(700);

            final List<Object> answers = new ArrayList<>(1);
            final List<String> logs = CapturedLogs.during(() -> answers.add(write.apply(rows, row)));

            assertThat(answers).as("D (1.5 s) has not passed, but D less the write reserve (0.5 s) has")
                    .containsExactly(lostAnswer);
            assertThat(stored()).isEqualTo(before);
            assertThat(stored()).containsEntry("status", "IN_PROGRESS").containsEntry("unclaimed", false);
            assertThat(logs).as("identifiers only: the batch's log reference and the hearing id").containsExactly(
                    "Pipeline write not made: batch=" + BULK + ", hearing=" + hearing
                            + ", the processing deadline left no time; the transaction was rolled back");
        }

        @Test
        void a_write_with_time_left_should_be_made() {
            final JdbcHearingRows rows = store(Duration.ofSeconds(3), Duration.ofMillis(1000), Duration.ofMillis(200));
            final PipelineRow row = claim(rows);

            assertThat(rows.finish(row, row.rowVersion(), FinalOutcome.DEPENDENCY_UNAVAILABLE, null)).isTrue();
            assertThat(stored()).containsEntry("status", "TECHNICAL_FAILURE")
                    .containsEntry("failure_code", "DEPENDENCY_UNAVAILABLE").containsEntry("unclaimed", true);
        }
    }

    @Nested
    @DisplayName("A first back-off never runs past the step's budget (FR-035)")
    class BackOffBudget {

        @Test
        void a_first_reference_data_back_off_at_read_should_be_due_by_the_end_of_a_budget_shorter_than_its_delay() {
            WIREMOCK.stubFor(get(urlPathEqualTo(PipelineRows.DEFINITIONS_PATH)).willReturn(aResponse().withStatus(503)));
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing
                               SET status = 'IN_PROGRESS', step = 'READ', version_read = 0, recheck_passed_at = now(),
                                   step_started_at = NULL, attempts = 0
                             WHERE hearing_id = :h""")
                    .param("h", hearing).update();
            final FaultyRows rows = instance();
            final Backoff shortBudget = new Backoff(List.of(Duration.ofMinutes(1)), Duration.ofMinutes(2),
                    Duration.ofSeconds(10));

            worker(rows, commands(), WAIT, SEND_WINDOW, shortBudget).run(claim(rows));

            assertThat(stored()).containsEntry("step", "READ").containsEntry("attempts", 1)
                    .containsEntry("started", true).containsEntry("unclaimed", true)
                    .containsEntry("failure_detail", "step=save;dependency=referencedata;status=503");
            final Double dueIn = jdbc.sql("""
                            SELECT EXTRACT(EPOCH FROM next_attempt_at - step_started_at)
                            FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                    .param("h", hearing).query(Double.class).single();
            assertThat(dueIn).as("due at the budget's end (10 s), not after the first step (1 min)")
                    .isCloseTo(10.0, within(0.5));
        }

        @Test
        void a_reference_data_answer_not_in_by_the_answer_by_time_should_back_the_save_off_not_lose_the_write() {
            // D is 2 s away, so the answers must be in within 0.5 s (less the 1 s write reserve and 0.5 s idle
            // limit); reference data answers after 1.5 s, inside its own 2 s read timeout.
            WIREMOCK.stubFor(get(urlPathEqualTo(PipelineRows.DEFINITIONS_PATH)).willReturn(okJson(PipelineRows.DEFINITIONS)
                    .withFixedDelay(1500)));
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing
                               SET status = 'IN_PROGRESS', step = 'READ', version_read = 0, recheck_passed_at = now(),
                                   step_started_at = NULL, attempts = 0
                             WHERE hearing_id = :h""")
                    .param("h", hearing).update();
            final FaultyRows rows = store(Duration.ofSeconds(2), RESERVE, IDLE);

            worker(rows, commands(), WAIT).run(claim(rows));

            assertThat(stored()).containsEntry("step", "READ").containsEntry("attempts", 1)
                    .containsEntry("unclaimed", true)
                    .containsEntry("failure_detail", "step=save;dependency=referencedata;failure=deadline");
            WIREMOCK.verify(0, postRequestedFor(urlPathMatching(COMMANDS_PATH + ".*")));
        }
    }

    @Nested
    @DisplayName("The pre-send check close to the deadline (plan.md, Pre-send check)")
    class PreSendCheck {

        /** What the worker asks for: connect + read timeout (17 s) plus the write reserve (5 s). */
        private static final Duration TIME_LEFT_NEEDED = Duration.ofSeconds(22);

        @Test
        void a_send_with_less_than_a_whole_call_plus_the_write_reserve_left_before_D_should_not_be_sent() {
            final JdbcHearingRows rows = store(Duration.ofSeconds(20), Duration.ofSeconds(1), Duration.ofMillis(200));
            final PipelineRow row = claim(rows);
            final Map<String, Object> before = stored();

            assertThat(rows.mayStillSend(row, row.rowVersion(), false, TIME_LEFT_NEEDED))
                    .as("D is about 20 s away: more than connect + read timeout (17 s), less than that plus the "
                            + "write reserve (22 s)").isFalse();
            assertThat(stored()).isEqualTo(before);
        }

        @Test
        void a_send_with_a_whole_call_plus_the_write_reserve_left_before_D_should_be_sent() {
            final JdbcHearingRows rows = store(Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofMillis(200));
            final PipelineRow row = claim(rows);

            assertThat(rows.mayStillSend(row, row.rowVersion(), false, TIME_LEFT_NEEDED)).isTrue();
        }
    }

    @Nested
    @DisplayName("A send through the worker close to D (T008's gate: worker, write guard, PostgreSQL)")
    class CloseToTheDeadline {

        @Test
        void a_send_with_a_whole_call_and_the_write_reserve_left_should_get_its_full_read_timeout_and_be_recorded_before_D() {
            seed(Command.SHARE);
            WIREMOCK.stubFor(post(urlPathMatching(COMMANDS_PATH + "/.*"))
                    .willReturn(aResponse().withStatus(202).withFixedDelay(4000)));
            final FaultyRows rows = store(Duration.ofMillis(4500), RESERVE, IDLE);
            final long claimed = System.nanoTime();
            final PipelineRow row = claim(rows);

            worker(rows, commands(), WAIT).run(row);

            final Duration ran = Duration.ofNanos(System.nanoTime() - claimed);
            assertThat(commandsSent()).hasSize(1);
            assertThat(ran).as("the call waited its whole read timeout (2 s), then its result was recorded"
                    + " before D (4.5 s)").isBetween(READ, Duration.ofMillis(4500));
            assertThat(stored()).containsEntry("status", "IN_PROGRESS").containsEntry("step", "SHARE_SENT")
                    .containsEntry("attempts", 0).containsEntry("failure_detail", null)
                    .containsEntry("unclaimed", true).containsEntry("due", false);
        }

        @Test
        void a_send_with_less_than_a_whole_call_and_the_write_reserve_left_should_not_be_sent() {
            seed(Command.SHARE);
            final FaultyRows rows = store(Duration.ofSeconds(3), RESERVE, IDLE);
            final PipelineRow row = claim(rows);

            worker(rows, commands(), WAIT).run(row);

            assertThat(commandsSent()).isEmpty();
            assertThat(stored()).containsEntry("step", "ATTENDANCE_SENT").containsEntry("attempts", 1)
                    .containsEntry("failure_detail", "step=share;failure=pre-send-check").containsEntry("share_ids", "")
                    .containsEntry("unclaimed", true);
            assertThat(holdsSlot()).isTrue();
        }
    }

    @Nested
    @DisplayName("An instance stopped either side of the restart window (scenario 1; SC-004)")
    class RestartWindow {

        @ParameterizedTest
        @EnumSource(Command.class)
        void an_instance_stopped_after_b_and_before_the_send_should_leave_the_row_possibly_sent_and_never_resend_it(
                final Command command) {
            seed(command);
            final FaultyRows stopping = instance();
            stopping.beforePreSend(() -> {
                throw new InstanceStopped();
            });
            final PipelineRow row = claim(stopping, "instance-a");

            assertThatThrownBy(() -> worker(stopping, commands(), WAIT).run(row)).isInstanceOf(InstanceStopped.class);

            assertThat(commandsSent()).as("stopped before the send").isEmpty();
            assertThat(stored()).containsEntry("step", command.sentStep)
                    .containsEntry("command_correlation_id", command.id(hearing)).containsEntry("unclaimed", false)
                    .containsEntry("share_ids", command == Command.SHARE ? command.id(hearing) : "");

            expireClaimAndMakeDue();
            final FaultyRows other = instance();
            worker(other, commands(), WAIT).run(claim(other, "instance-b"));

            assertThat(commandsSent()).as("the row waits as possibly sent: never sent again in its attempt").isEmpty();
            assertThat(stored()).containsEntry("status", "IN_PROGRESS").containsEntry("step", command.sentStep)
                    .containsEntry("command_correlation_id", command.id(hearing)).containsEntry("unclaimed", true)
                    .containsEntry("due", false);
            assertThat(holdsSlot()).isTrue();
        }

        @ParameterizedTest
        @EnumSource(Command.class)
        void an_instance_stopped_after_the_send_should_leave_one_request_and_the_outcome_005_records_should_move_the_row_on(
                final Command command) {
            seed(command);
            final FaultyRows stopping = instance();
            final HearingCommands stopsAfterTheSend = new AroundCommands(commands(), () -> {}, () -> {
                throw new InstanceStopped();
            });

            assertThatThrownBy(() -> worker(stopping, stopsAfterTheSend, WAIT).run(claim(stopping, "instance-a")))
                    .isInstanceOf(InstanceStopped.class);
            assertThat(idsSent()).containsExactly(command.id(hearing));
            assertThat(stored()).containsEntry("step", command.sentStep).containsEntry("unclaimed", false);

            final FaultyRows other = instance();
            if (command == Command.ATTENDANCE) {
                confirmedAsFiveRecordsIt(D1);
                worker(other, commands(), WAIT).run(claim(other, "instance-b"));

                assertThat(idsSent()).as("the confirmed row's next step, by another instance")
                        .containsExactly(command.id(hearing), PipelineRows.attendanceId(hearing, D2));
            } else if (command == Command.SAVE) {
                PipelineRows.saved(jdbc, hearing);
                worker(other, commands(), WAIT).run(claim(other, "instance-b"));

                assertThat(idsSent()).as("the confirmed save's next step, by another instance")
                        .containsExactly(command.id(hearing), PipelineRows.attendanceId(hearing, D1));
            } else {
                settledAs("SUCCESS");

                assertThat(other.claim("instance-b", 1, Set.of(BULK))).as("a final row is never claimed").isEmpty();
                assertThat(idsSent()).hasSize(1);
                assertThat(stored()).containsEntry("status", "SUCCESS").containsEntry("unclaimed", true);
                assertThat(holdsSlot()).isFalse();
            }
        }
    }

    @Nested
    @DisplayName("Stalled workers (scenario 2; SC-004)")
    class StalledWorkers {

        @ParameterizedTest
        @EnumSource(Command.class)
        void a_worker_whose_claim_another_instance_has_taken_should_send_nothing_and_write_nothing(
                final Command command) {
            seed(command);
            final FaultyRows stalled = instance();
            final PipelineRow stale = claim(stalled, "instance-a");
            expireClaimAndMakeDue();
            final FaultyRows other = instance();
            final PipelineRow current = claim(other, "instance-b");
            final Map<String, Object> taken = stored();

            worker(stalled, commands(), WAIT).run(stale);

            assertThat(commandsSent()).as("its (b) lost: it had not begun to send").isEmpty();
            assertThat(stored()).isEqualTo(taken);

            worker(other, commands(), WAIT).run(current);
            assertThat(idsSent()).as("sent once, by the instance holding the claim").containsExactly(command.id(hearing));
        }

        @ParameterizedTest
        @EnumSource(Command.class)
        void a_worker_with_its_token_still_current_past_the_deadline_on_the_database_clock_should_write_nothing(
                final Command command) {
            seed(command);
            final FaultyRows rows = instance();
            final PipelineRow row = claim(rows);
            jdbc.sql("UPDATE bulk_resulting_hearing SET claim_deadline_at = clock_timestamp() - interval '1 second'"
                    + " WHERE hearing_id = :h").param("h", hearing).update();
            final Map<String, Object> before = stored();

            worker(rows, commands(), WAIT).run(row);

            assertThat(commandsSent()).isEmpty();
            assertThat(stored()).isEqualTo(before);
        }

        @ParameterizedTest
        @EnumSource(Command.class)
        void a_worker_stalled_past_its_send_window_after_b_should_send_no_byte_and_roll_back(final Command command) {
            seed(command);
            final Duration window = Duration.ofMillis(300);
            final long[] prepared = new long[1];
            final FaultyRows rows = instance();
            rows.beforePreSend(() -> prepared[0] = System.nanoTime());
            final HearingCommands stalls = new AroundCommands(commands(), () -> await().atMost(Duration.ofSeconds(5))
                    .until(() -> System.nanoTime() - prepared[0] > window.toNanos()), null);

            worker(rows, stalls, WAIT, window).run(claim(rows));

            assertThat(commandsSent()).as("the write guard refused the body").isEmpty();
            assertThat(stored()).containsEntry("step", command.fromStep).containsEntry("attempts", 1)
                    .containsEntry("failure_detail", "step=" + command.detailStep
                            + ";dependency=hearing;failure=send-window")
                    .containsEntry("share_ids", "").containsEntry("unclaimed", true);
        }

        @Test
        void a_confirmation_recorded_while_a_worker_holds_the_row_should_make_its_writes_change_nothing() {
            seed(Command.ATTENDANCE);
            final FaultyRows rows = instance();
            final HearingCommands confirmedMeanwhile = new AroundCommands(commands(), () -> {}, () -> {
                confirmedAsFiveRecordsIt(D1);
                return new CallResult.Accepted();
            });

            worker(rows, confirmedMeanwhile, WAIT).run(claim(rows, "instance-a"));

            assertThat(stored()).as("the worker's release lost: the row is as 005 left it")
                    .containsEntry("step", "ATTENDANCE_SENT").containsEntry("pending", null)
                    .containsEntry("confirmed", D1.toString()).containsEntry("unclaimed", true)
                    .containsEntry("due", true);

            final FaultyRows other = instance();
            worker(other, commands(), WAIT).run(claim(other, "instance-b"));
            assertThat(idsSent()).as("the confirmed row's next step is sent by any instance")
                    .containsExactly(PipelineRows.attendanceId(hearing, D1), PipelineRows.attendanceId(hearing, D2));
        }
    }

    @Nested
    @DisplayName("Uncertain results: neither retried nor backed off (scenario 4)")
    class Uncertain {

        static Stream<Arguments> uncertain() {
            final List<Arguments> cases = new ArrayList<>();
            for (final Command command : Command.values()) {
                cases.add(Arguments.of(command, Named.of("a 503", aResponse().withStatus(503))));
                cases.add(Arguments.of(command, Named.of("a read timeout",
                        aResponse().withStatus(202).withFixedDelay(3000))));
                cases.add(Arguments.of(command, Named.of("a reset after the request was written",
                        aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))));
            }
            return cases.stream();
        }

        @ParameterizedTest
        @MethodSource("uncertain")
        void an_uncertain_command_should_wait_as_if_accepted_and_only_an_attendance_be_sent_again_as_its_one_repeat(
                final Command command, final ResponseDefinitionBuilder answer) {
            seed(command);
            WIREMOCK.stubFor(post(urlPathMatching(COMMANDS_PATH + "(/.*)?")).willReturn(answer));
            final FaultyRows rows = instance();

            worker(rows, commands(), ONE_REPEAT).run(claim(rows));

            assertThat(idsSent()).containsExactly(command.id(hearing));
            assertThat(stored()).as("waits as if accepted: no back-off, no retry").containsEntry("status", "IN_PROGRESS")
                    .containsEntry("step", command.sentStep).containsEntry("attempts", 0)
                    .containsEntry("failure_detail", null).containsEntry("unclaimed", true).containsEntry("due", false);

            expireClaimAndMakeDue();
            worker(rows, commands(), ONE_REPEAT).run(claim(rows));
            expireClaimAndMakeDue();
            worker(rows, commands(), ONE_REPEAT).run(claim(rows));

            if (command == Command.ATTENDANCE) {
                assertThat(idsSent()).as("an attendance only as its one repeat, with the same id")
                        .containsExactly(command.id(hearing), command.id(hearing));
            } else {
                assertThat(idsSent()).as("a save or share is never sent again in its attempt").hasSize(1);
            }
            assertThat(stored()).containsEntry("status", "IN_PROGRESS").containsEntry("step", command.sentStep);
        }
    }

    @Nested
    @DisplayName("Not sent, and rejected (scenario 5); the share's id (plan.md, FaultIT)")
    class NotSentAndRejected {

        @ParameterizedTest
        @EnumSource(Command.class)
        void a_command_refused_before_any_byte_should_be_sent_again_after_the_back_off_with_the_same_id(
                final Command command) throws IOException {
            final String earlier = BULK + ":" + hearing + ":" + DAY + ":0:share";
            seed(command.fromStep, (command.extra(hearing).isEmpty() ? "" : command.extra(hearing) + ", ")
                    + "share_correlation_ids = ARRAY['" + earlier + "']");
            final FaultyRows rows = instance();

            worker(rows, commandsAt(refusingBaseUrl()), WAIT).run(claim(rows));

            assertThat(stored()).as("shown not sent: rolled back, its share id dropped and the earlier kept")
                    .containsEntry("step", command.fromStep).containsEntry("command_correlation_id", command.id(hearing))
                    .containsEntry("attempts", 1).containsEntry("share_ids", earlier)
                    .containsEntry("failure_detail", "step=" + command.detailStep
                            + ";dependency=hearing;failure=connection-refused")
                    .containsEntry("unclaimed", true).containsEntry("due", false);
            assertThat(holdsSlot()).isTrue();

            expireClaimAndMakeDue();
            worker(rows, commands(), WAIT).run(claim(rows));

            assertThat(idsSent()).containsExactly(command.id(hearing));
            assertThat(stored()).containsEntry("step", command.sentStep).containsEntry("attempts", 1)
                    .containsEntry("share_ids", command == Command.SHARE ? earlier + "," + command.id(hearing) : earlier);
        }

        @Test
        void an_attendance_refused_before_any_byte_should_not_be_sent_again_once_its_outcome_is_recorded()
                throws IOException {
            seed(Command.ATTENDANCE);
            final FaultyRows rows = instance();
            worker(rows, commandsAt(refusingBaseUrl()), WAIT).run(claim(rows));
            confirmedAsFiveRecordsIt(D1);

            worker(rows, commands(), WAIT).run(claim(rows));

            assertThat(idsSent()).as("D1's outcome came first: the next defendant is sent")
                    .containsExactly(PipelineRows.attendanceId(hearing, D2));
        }

        @Test
        void an_attendance_repeat_refused_before_any_byte_should_be_sent_again_after_the_back_off_with_the_same_id()
                throws IOException {
            seed("ATTENDANCE_SENT", "pending_defendant_id = '" + D1 + "', command_correlation_id = '"
                    + PipelineRows.attendanceId(hearing, D1) + "', step_started_at = now() - interval '2 minutes'");
            final FaultyRows rows = instance();

            worker(rows, commandsAt(refusingBaseUrl()), ONE_REPEAT).run(claim(rows));

            assertThat(jdbc.sql("SELECT repeat_used_correlation_id IS NULL FROM bulk_resulting_hearing WHERE hearing_id = :h")
                    .param("h", hearing).query(Boolean.class).single()).as("the repeat's marker rolled back").isTrue();
            assertThat(stored()).containsEntry("attempts", 1).containsEntry("pending", D1.toString());

            expireClaimAndMakeDue();
            worker(rows, commands(), ONE_REPEAT).run(claim(rows));

            assertThat(idsSent()).containsExactly(PipelineRows.attendanceId(hearing, D1));
        }

        @Test
        void a_lost_rollback_should_keep_the_share_id() throws IOException {
            seed(Command.SHARE);
            final FaultyRows rows = instance();
            final HearingCommands movedMeanwhile = new AroundCommands(commandsAt(refusingBaseUrl()), () -> {}, () -> {
                jdbc.sql("UPDATE bulk_resulting_hearing SET row_version = row_version + 1 WHERE hearing_id = :h")
                        .param("h", hearing).update();
                return new CallResult.NotSent("failure=connection-refused");
            });

            worker(rows, movedMeanwhile, WAIT).run(claim(rows));

            assertThat(stored()).as("left as (b) wrote it: possibly sent").containsEntry("step", "SHARE_SENT")
                    .containsEntry("share_ids", PipelineRows.shareId(hearing)).containsEntry("attempts", 0);
        }

        static Stream<Arguments> rejected() {
            final List<Arguments> cases = new ArrayList<>();
            final List<Integer> statuses = List.of(400, 404, 409, 415);
            for (final Command command : Command.values()) {
                for (final int status : statuses) {
                    cases.add(Arguments.of(command, status));
                }
            }
            return cases.stream();
        }

        @ParameterizedTest
        @MethodSource("rejected")
        void a_rejected_command_should_be_a_technical_failure_at_once(final Command command, final int status) {
            seed(command);
            WIREMOCK.stubFor(post(urlPathMatching(COMMANDS_PATH + "(/.*)?")).willReturn(aResponse().withStatus(status)));
            final FaultyRows rows = instance();

            worker(rows, commands(), WAIT).run(claim(rows));

            assertThat(commandsSent()).hasSize(1);
            assertThat(stored()).containsEntry("status", "TECHNICAL_FAILURE")
                    .containsEntry("failure_code", "REQUEST_REJECTED")
                    .containsEntry("failure_detail", "step=" + command.detailStep + ";dependency=hearing;status=" + status)
                    .containsEntry("unclaimed", true).containsEntry("not_due", true);
            assertThat(holdsSlot()).isFalse();
        }
    }

    @Nested
    @DisplayName("The budget ending between (b) and the pre-send check (plan.md, FaultIT)")
    class BudgetBetweenBAndThePreSendCheck {

        @ParameterizedTest
        @EnumSource(Command.class)
        void a_retry_whose_budget_ends_after_its_b_should_not_be_sent_and_its_next_claim_should_fail_it(
                final Command command) {
            seedRetryEndingSoon(command);
            final FaultyRows rows = instance();
            rows.beforePreSend(FaultIT.this::awaitBudgetSpent);

            worker(rows, commands(), WAIT).run(claim(rows));

            assertThat(commandsSent()).isEmpty();
            assertThat(stored()).containsEntry("step", command.fromStep).containsEntry("attempts", 2)
                    .containsEntry("failure_detail", "step=" + command.detailStep + ";failure=pre-send-check")
                    .containsEntry("due", true);

            final FaultyRows next = instance();
            next.beforePreSend(() -> {
                throw new AssertionError("no pre-send check: the budget is spent at the claim");
            });
            worker(next, commands(), WAIT).run(claim(next));

            assertThat(commandsSent()).isEmpty();
            assertThat(stored()).containsEntry("status", "TECHNICAL_FAILURE")
                    .containsEntry("failure_code", "DEPENDENCY_UNAVAILABLE").containsEntry("unclaimed", true);
            assertThat(holdsSlot()).isFalse();
        }

        @Test
        void a_first_save_after_a_back_off_whose_budget_ends_after_its_b_should_not_be_sent_and_its_next_claim_should_fail_it() {
            // A reference data back-off at READ started the save's budget; the save's id is new, so this is
            // not a retry of a command, but the step's budget still binds the pre-send check (FR-035).
            seed("READ", "attempts = 1, step_started_at = now() - interval '15 minutes' + interval '2 seconds'");
            final FaultyRows rows = instance();
            rows.beforePreSend(FaultIT.this::awaitBudgetSpent);

            worker(rows, commands(), WAIT).run(claim(rows));

            assertThat(commandsSent()).isEmpty();
            assertThat(stored()).containsEntry("step", "READ").containsEntry("attempts", 1)
                    .containsEntry("failure_detail", "step=save;failure=pre-send-check").containsEntry("due", true);

            final FaultyRows next = instance();
            next.beforePreSend(() -> {
                throw new AssertionError("no pre-send check: the budget is spent at the claim");
            });
            worker(next, commands(), WAIT).run(claim(next));

            assertThat(commandsSent()).isEmpty();
            assertThat(stored()).containsEntry("status", "TECHNICAL_FAILURE")
                    .containsEntry("failure_code", "DEPENDENCY_UNAVAILABLE").containsEntry("unclaimed", true);
            assertThat(holdsSlot()).isFalse();
        }

        @Test
        void a_repeat_at_attempts_0_whose_budget_ends_after_its_b_should_not_be_sent_and_its_next_claim_should_fail_it() {
            seed("ATTENDANCE_SENT", "pending_defendant_id = '" + D1 + "', command_correlation_id = '"
                    + PipelineRows.attendanceId(hearing, D1) + "', attempts = 0,"
                    + " step_started_at = now() - interval '15 minutes' + interval '2 seconds'");
            final FaultyRows rows = instance();
            rows.beforePreSend(FaultIT.this::awaitBudgetSpent);

            worker(rows, commands(), ONE_REPEAT).run(claim(rows));

            assertThat(commandsSent()).isEmpty();
            assertThat(stored()).containsEntry("step", "ATTENDANCE_SENT").containsEntry("attempts", 1)
                    .containsEntry("failure_detail", "step=att;failure=pre-send-check").containsEntry("due", true);

            worker(rows, commands(), ONE_REPEAT).run(claim(rows));

            assertThat(commandsSent()).isEmpty();
            assertThat(stored()).containsEntry("status", "TECHNICAL_FAILURE")
                    .containsEntry("failure_code", "DEPENDENCY_UNAVAILABLE");
        }
    }

    @Nested
    @DisplayName("A rolling deploy over three instances (scenario 6; SC-004)")
    class RollingDeploy {

        @Test
        void rows_held_by_a_stopped_instance_should_run_again_within_the_claim_none_lost_claimed_or_shared_twice() {
            final List<UUID> hearings = List.of(hearing, UUID.randomUUID(), UUID.randomUUID());
            final UUID unconfirmed = UUID.randomUUID();
            final UUID done = UUID.randomUUID();
            seed(Command.SHARE);
            for (final UUID other : hearings.subList(1, 3)) {
                PipelineRows.row(jdbc, other, "IN_PROGRESS", "ATTENDANCE_SENT", "recheck_passed_at = now(), "
                        + Command.SHARE.extra(other));
            }
            PipelineRows.row(jdbc, unconfirmed, "UNCONFIRMED", "SHARE_SENT", "");
            PipelineRows.row(jdbc, done, "SUCCESS", "SHARE_SENT", "");
            final Map<String, Object> unconfirmedBefore = stored(unconfirmed);
            final Map<String, Object> doneBefore = stored(done);
            final Duration claim = Duration.ofSeconds(3);
            final FaultyRows stopping = store(claim, Duration.ofSeconds(2), Duration.ofMillis(500), Duration.ofMillis(200));
            final FaultyRows second = instance();
            final FaultyRows third = instance();

            final long stopped = System.nanoTime();
            assertThat(stopping.claim("instance-a", 10, Set.of(BULK))).as("claimed, then the instance stops")
                    .hasSize(3);
            assertThat(second.claim("instance-b", 10, Set.of(BULK))).as("never two claims on a row").isEmpty();

            await().atMost(claim.plusSeconds(5)).pollInterval(Duration.ofMillis(100)).until(() -> {
                second.claim("instance-b", 1, Set.of(BULK)).forEach(row -> worker(second, commands(), WAIT).run(row));
                third.claim("instance-c", 1, Set.of(BULK)).forEach(row -> worker(third, commands(), WAIT).run(row));
                return commandsSent().size() >= 3;
            });

            assertThat(Duration.ofNanos(System.nanoTime() - stopped)).as("run again once the claim (3 s) expired")
                    .isBetween(claim, claim.plusSeconds(5));
            assertThat(idsSent()).as("each hearing shared once").containsExactlyInAnyOrderElementsOf(
                    hearings.stream().map(PipelineRows::shareId).toList());
            for (final UUID each : hearings) {
                assertThat(stored(each)).containsEntry("step", "SHARE_SENT").containsEntry("unclaimed", true);
            }
            assertThat(stored(unconfirmed)).as("an UNCONFIRMED row is never claimed").isEqualTo(unconfirmedBefore);
            assertThat(stored(done)).as("a final row is never claimed").isEqualTo(doneBefore);
            assertThat(jdbc.sql("""
                            SELECT count(*) FROM bulk_inflight s
                            FULL JOIN bulk_resulting_hearing h ON h.inflight_slot = s.token_id
                            WHERE (s.hearing_id IS NOT NULL OR h.inflight_slot IS NOT NULL)
                              AND (s.hearing_id IS DISTINCT FROM h.hearing_id OR s.bulk_id IS DISTINCT FROM h.bulk_id)""")
                    .query(Integer.class).single()).as("both sides of every slot agree").isZero();
        }
    }

    @Nested
    @DisplayName("A rolling deploy through the save (scenario 6; SC-004)")
    class RollingDeployThroughTheSave {

        @Test
        void rows_at_read_held_by_a_stopped_instance_should_be_saved_once_each_by_the_others() {
            final List<UUID> hearings = List.of(hearing, UUID.randomUUID(), UUID.randomUUID());
            seed(Command.SAVE);
            for (final UUID other : hearings.subList(1, 3)) {
                PipelineRows.row(jdbc, other, "IN_PROGRESS", "READ", "recheck_passed_at = now()");
            }
            final Duration claim = Duration.ofSeconds(3);
            final FaultyRows stopping = store(claim, Duration.ofSeconds(2), Duration.ofMillis(500), Duration.ofMillis(200));
            final FaultyRows second = instance();
            final FaultyRows third = instance();

            final long stopped = System.nanoTime();
            assertThat(stopping.claim("instance-a", 10, Set.of(BULK))).as("claimed, then the instance stops")
                    .hasSize(3);
            assertThat(second.claim("instance-b", 10, Set.of(BULK))).as("never two claims on a row").isEmpty();

            await().atMost(claim.plusSeconds(5)).pollInterval(Duration.ofMillis(100)).until(() -> {
                second.claim("instance-b", 1, Set.of(BULK)).forEach(row -> worker(second, commands(), WAIT).run(row));
                third.claim("instance-c", 1, Set.of(BULK)).forEach(row -> worker(third, commands(), WAIT).run(row));
                return commandsSent().size() >= 3;
            });

            assertThat(Duration.ofNanos(System.nanoTime() - stopped)).as("run again once the claim (3 s) expired")
                    .isBetween(claim, claim.plusSeconds(5));
            assertThat(idsSent()).as("each hearing saved once").containsExactlyInAnyOrderElementsOf(
                    hearings.stream().map(PipelineRows::saveId).toList());
            for (final UUID each : hearings) {
                assertThat(stored(each)).containsEntry("step", "DRAFT_SENT").containsEntry("unclaimed", true);
            }
        }
    }

    @Nested
    @DisplayName("The attendance overwrite race (plan.md, FaultIT; FR-037)")
    class AttendanceOverwrite {

        @Test
        void a_clerks_attendance_between_bulks_attendance_and_its_repeat_should_be_replaced_as_the_spec_accepts()
                throws IOException, InterruptedException {
            seed(Command.ATTENDANCE);
            final FaultyRows rows = instance();
            worker(rows, commands(), ONE_REPEAT).run(claim(rows));
            clerksAttendance();

            expireClaimAndMakeDue();
            worker(rows, commands(), ONE_REPEAT).run(claim(rows));

            final List<LoggedRequest> sent = commandsSent();
            assertThat(sent).extracting(request -> MAPPER.readTree(request.getBodyAsString())
                    .path("attendanceDay").path("attendanceType").asString())
                    .as("bulk's, the clerk's, then bulk's repeat, which replaces the clerk's in hearing")
                    .containsExactly("NOT_PRESENT", "IN_PERSON", "NOT_PRESENT");
            assertThat(sent.get(2).getHeader("CPPCLIENTCORRELATIONID")).isEqualTo(PipelineRows.attendanceId(hearing, D1));
        }

        /** A clerk's own attendance for D1, made in hearing outside bulk (no bulk correlation id). */
        private void clerksAttendance() throws IOException, InterruptedException {
            final String body = """
                    {"hearingId": "%s", "defendantId": "%s", "attendanceDay": {"day": "%s", "attendanceType": "IN_PERSON"}}"""
                    .formatted(hearing, D1, DAY);
            try (HttpClient client = HttpClient.newHttpClient()) {
                client.send(HttpRequest.newBuilder(URI.create(Loopback.baseUrl(WIREMOCK) + COMMANDS_PATH))
                        .header("CJSCPPUID", UUID.randomUUID().toString())
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding());
            }
        }
    }

    @Nested
    @DisplayName("A request held between the write guard and its first byte (scenario 8; SC-004)")
    class HeldRequest {

        private final HoldingTransport transport = new HoldingTransport();
        private final Duration window = Duration.ofMillis(300);

        private CompletableFuture<Void> shareHeld(final FaultyRows rows) throws InterruptedException {
            final PipelineRow row = claim(rows);
            final PipelineWorker worker = worker(rows, new HearingCommandClient(Loopback.baseUrl(WIREMOCK), transport),
                    WAIT, window);
            final CompletableFuture<Void> run = CompletableFuture.runAsync(() -> worker.run(row));
            assertThat(transport.awaitHeld()).as("the request passed the guard and is held before its body").isTrue();
            await().atMost(Duration.ofSeconds(5)).until(() -> transport.heldLongerThan(window));
            return run;
        }

        @Test
        void a_share_reaching_hearing_after_its_row_was_settled_should_be_the_request_recorded_and_change_nothing()
                throws Exception {
            seed(Command.SHARE);
            final FaultyRows rows = instance();
            final CompletableFuture<Void> run = shareHeld(rows);
            final String recorded = (String) stored().get("command_correlation_id");
            settledAs("SHARED_ELSEWHERE");
            final Map<String, Object> settled = stored();

            transport.release();
            run.get(30, TimeUnit.SECONDS);

            assertThat(idsSent()).as("the request recorded as sent, past its send window, unchanged")
                    .containsExactly(recorded);
            assertThat(MAPPER.readTree(commandsSent().getFirst().getBodyAsString()).path("version").asInt())
                    .as("at the version read plus one").isEqualTo(1);
            assertThat(stored()).as("a request reaching hearing after its row was settled changes nothing")
                    .isEqualTo(settled);
        }

        @Test
        void a_save_reaching_hearing_after_the_version_moved_on_should_be_the_request_recorded_and_change_nothing()
                throws Exception {
            seed(Command.SAVE);
            final FaultyRows rows = instance();
            final CompletableFuture<Void> run = shareHeld(rows);
            final String recorded = (String) stored().get("command_correlation_id");
            parkedAsFiveRecordsAConflict();
            final Map<String, Object> parked = stored();

            transport.release();
            run.get(30, TimeUnit.SECONDS);

            assertThat(idsSent()).as("the save recorded as sent, past its send window, unchanged")
                    .containsExactly(recorded);
            assertThat(MAPPER.readTree(commandsSent().getFirst().getBodyAsString()).path("version").asInt())
                    .as("at the version read plus one, which hearing refuses once a clerk's save moved it on")
                    .isEqualTo(1);
            assertThat(stored()).as("a save reaching hearing after the row was parked changes nothing")
                    .isEqualTo(parked);
        }

        /** 005's park after a clerk's save took the version (row contract, Park): UNCONFIRMED, slot released. */
        private void parkedAsFiveRecordsAConflict() {
            settledAs("UNCONFIRMED");
            jdbc.sql("UPDATE bulk_resulting_hearing SET failure_code = 'CONFLICT_PENDING' WHERE hearing_id = :h")
                    .param("h", hearing).update();
        }

        @Test
        void a_share_reaching_hearing_late_with_nothing_changed_should_wait_for_the_outcome_005_records()
                throws Exception {
            seed(Command.SHARE);
            final FaultyRows rows = instance();
            final CompletableFuture<Void> run = shareHeld(rows);

            transport.release();
            run.get(30, TimeUnit.SECONDS);

            assertThat(idsSent()).containsExactly(PipelineRows.shareId(hearing));
            assertThat(stored()).containsEntry("status", "IN_PROGRESS").containsEntry("step", "SHARE_SENT")
                    .containsEntry("unclaimed", true);
            settledAs("SUCCESS");
            assertThat(stored()).containsEntry("status", "SUCCESS");
            assertThat(holdsSlot()).isFalse();
        }
    }

    @Nested
    @DisplayName("The repeat's record (recordRepeatSent), against PostgreSQL")
    class RepeatRecord {

        private JdbcHearingRows rows;
        private PipelineRow row;

        @BeforeEach
        void claimAtAttendanceSent() {
            PipelineRows.clear(jdbc);
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "ATTENDANCE_SENT",
                    "command_correlation_id = 'c-1', pending_defendant_id = '" + D1 + "', step_started_at = now()");
            rows = store(Duration.ofMinutes(1), Duration.ofSeconds(1), Duration.ofSeconds(5));
            row = claim(rows);
        }

        private Map<String, Object> repeatColumns() {
            return jdbc.sql("""
                            SELECT row_version, repeat_used_correlation_id, claim_token IS NULL AS unclaimed,
                                   EXTRACT(EPOCH FROM next_attempt_at - now()) AS wait_seconds
                            FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                    .param("h", hearing).query().singleRow();
        }

        @Test
        void a_repeat_sent_should_mark_the_correlation_id_used_and_wait_again_under_the_claim() {
            assertThat(rows.recordRepeatSent(row, Duration.ofSeconds(30))).contains(row.rowVersion() + 1);

            final Map<String, Object> stored = repeatColumns();
            assertThat(stored).containsEntry("row_version", row.rowVersion() + 1)
                    .containsEntry("repeat_used_correlation_id", "c-1").containsEntry("unclaimed", false);
            assertThat(((Number) stored.get("wait_seconds")).doubleValue()).isBetween(28.0, 30.5);
        }

        @Test
        void a_stale_version_should_write_nothing() {
            assertThat(rows.recordRepeatSent(row, Duration.ofSeconds(30))).isPresent();
            final Map<String, Object> after = stored();

            assertThat(rows.recordRepeatSent(row, Duration.ofSeconds(60))).isEmpty();
            assertThat(stored()).isEqualTo(after);
        }

        @Test
        void another_claim_token_should_write_nothing() {
            final Map<String, Object> before = stored();
            final PipelineRow other = new PipelineRow(row.ref(), row.rowVersion(), UUID.randomUUID(), row.step(),
                    row.attempt(), row.attempts(), row.pendingDefendantId(), row.confirmedDefendantIds(),
                    row.commandCorrelationId(), row.repeatUsedCorrelationId(), row.readTargets(), row.inflightSlot(),
                    row.budgetSpent(), row.recheckPassed(), row.batch(), row.claimDeadlineAt(), row.deadlineNanos(),
                    row.stepAge(), row.versionRead());

            assertThat(rows.recordRepeatSent(other, Duration.ofSeconds(30))).isEmpty();
            assertThat(stored()).isEqualTo(before);
            assertThat(repeatColumns()).containsEntry("repeat_used_correlation_id", null);
        }
    }
}

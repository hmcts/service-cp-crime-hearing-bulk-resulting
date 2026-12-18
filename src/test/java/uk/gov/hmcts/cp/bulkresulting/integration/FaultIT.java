package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D1;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.USER;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcHearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.FinalOutcome;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 004 User Story 5 against the row store and a real PostgreSQL: faults while a claim is held. This
 * slice covers the transaction bounds (plan.md, Transaction bounds): every transaction run under a
 * claim is bounded from the claim's processing deadline D, by the worker's monotonic clock before
 * each statement and by {@code lock_timeout} and {@code statement_timeout} computed by the server from
 * D and {@code clock_timestamp()}: D less the write reserve up to the fenced compare-and-set, D plus
 * it after. Later phases (T041) add the rest of User Story 5. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = "bulkresulting.pipeline.poll-interval=1h")
class FaultIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static final String WITHDRAWN_DETAIL = "step=read;dependency=usersgroups;failure=permission-withdrawn";

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private final UUID hearing = UUID.randomUUID();

    @BeforeEach
    void reset() {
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
    private JdbcHearingRows store(final Duration deadline, final Duration writeReserve, final Duration idleLimit) {
        return new JdbcHearingRows(jdbc, new TransactionTemplate(transactionManager), new JdbcHearingRows.Settings(
                Duration.ofMinutes(2), deadline, Duration.ofMinutes(15), writeReserve, idleLimit, 10),
                new NoOpPipelineObserver());
    }

    private PipelineRow claim(final JdbcHearingRows rows) {
        final List<PipelineRow> claimed = rows.claim("fault-it", 1, Set.of(BULK));
        assertThat(claimed).hasSize(1);
        return claimed.getFirst();
    }

    private Map<String, Object> stored() {
        return PipelineRows.read(jdbc, hearing);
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

    /** A final move or the permission sweep, with the status it moves the row to. */
    private record FinalMove(BiFunction<JdbcHearingRows, PipelineRow, Object> move, Object made, String toStatus) {
    }

    static Stream<Arguments> finalMoves() {
        return Stream.of(
                Arguments.of(Named.of("finish", new FinalMove((rows, row) -> rows.finish(row, row.rowVersion(),
                        FinalOutcome.DEPENDENCY_UNAVAILABLE, null), true, "TECHNICAL_FAILURE"))),
                Arguments.of(Named.of("finishShared", new FinalMove((rows, row) -> rows.finishShared(row,
                        row.rowVersion(), USER, LocalDate.of(2026, 12, 1)), true, "SHARED_ELSEWHERE"))),
                Arguments.of(Named.of("withdrawPermission", new FinalMove((rows, row) -> rows.withdrawPermission(row,
                        WITHDRAWN_DETAIL), 1, "NOT_ELIGIBLE"))));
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

        static Stream<Arguments> underClaim() {
            final LocalDate day = LocalDate.of(2026, 12, 1);
            return Stream.of(
                    lost("recordAttendanceSent", (rows, row) -> rows.recordAttendanceSent(row, "c-1", D1,
                            Duration.ofSeconds(30)), Optional.empty()),
                    lost("recordRepeatSent", (rows, row) -> rows.recordRepeatSent(row, Duration.ofSeconds(30)),
                            Optional.empty()),
                    lost("mayStillSend", (rows, row) -> rows.mayStillSend(row, row.rowVersion(), false,
                            Duration.ofSeconds(1)), false),
                    lost("release", (rows, row) -> rows.release(row, row.rowVersion()), false),
                    lost("waitAgain", (rows, row) -> rows.waitAgain(row, Duration.ofSeconds(5)), false),
                    lost("rollBackNotSent", (rows, row) -> rows.rollBackNotSent(row, row.rowVersion(),
                            Duration.ofSeconds(5), Duration.ofMinutes(15), "failure=send-window"), false),
                    lost("finish", (rows, row) -> rows.finish(row, row.rowVersion(), FinalOutcome.DEPENDENCY_UNAVAILABLE,
                            null), false),
                    lost("finishShared", (rows, row) -> rows.finishShared(row, row.rowVersion(), USER, day), false),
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

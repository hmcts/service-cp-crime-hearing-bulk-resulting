package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcDraftOwners;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcHearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.FinalOutcome;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ClaimKind;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PollGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.Rollup;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.StatusChange;
import uk.gov.hmcts.cp.bulkresulting.scheduling.ReadinessPollGate;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 004's hook ports (plan.md, Seams with 007): the default beans, and the row store's calls of
 * {@link PipelineObserver} in the claim, final-move, permission-sweep and template-pass transactions
 * and at each roll-up that changes the batch, against a real PostgreSQL. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = "bulkresulting.pipeline.poll-interval=1h")
class PipelineHooksIT {

    private static final BulkRef BATCH = new BulkRef(BULK, BULK);
    private static final String DETAIL = "step=read;dependency=hearing;status=503";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private PollGate pollGate;

    @Autowired
    private PipelineObserver pipelineObserver;

    @Autowired
    private CallObserver callObserver;

    private final Recording recording = new Recording();
    private JdbcHearingRows rows;

    private final UUID first = UUID.randomUUID();
    private final UUID resumed = UUID.randomUUID();
    private final UUID retaken = UUID.randomUUID();

    /** One call: its name, its arguments and whether a transaction was open. */
    private record Call(String name, List<Object> args, boolean inTransaction) {
    }

    /** Records each call with whether it was made in a transaction. */
    private static final class Recording implements PipelineObserver {

        private final List<Call> calls = new CopyOnWriteArrayList<>();

        private void add(final String name, final Object... args) {
            calls.add(new Call(name, List.of(args), TransactionSynchronizationManager.isActualTransactionActive()));
        }

        private List<Call> named(final String name) {
            return calls.stream().filter(call -> call.name().equals(name)).toList();
        }

        @Override
        public void claimed(final BulkRef bulkRef, final UUID hearingId, final ClaimKind kind, final boolean slotHeld,
                            final OffsetDateTime claimedAt) {
            add("claimed", bulkRef, hearingId, kind, slotHeld, claimedAt);
        }

        @Override
        public void finalMove(final StatusChange change) {
            add("finalMove", change);
        }

        @Override
        public void batchRolledUp(final BulkRef bulkRef, final Rollup previousRollup, final Rollup newRollup,
                                  final Map<String, Integer> countsByFinalStatus, final OffsetDateTime createdAt) {
            add("batchRolledUp", bulkRef, previousRollup, newRollup, countsByFinalStatus, createdAt);
        }
    }

    @BeforeEach
    void reset() {
        PipelineRows.clear(jdbc);
        PipelineRows.batch(jdbc, "NOT_PRESENT");
        rows = new JdbcHearingRows(jdbc, new TransactionTemplate(transactionManager), new JdbcHearingRows.Settings(
                Duration.ofMinutes(2), Duration.ofSeconds(90), Duration.ofMinutes(15), Duration.ofSeconds(5),
                Duration.ofSeconds(1), 10), recording, new JdbcDraftOwners(jdbc));
    }

    private void holdSlot(final UUID hearingId, final int slot) {
        jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :t")
                .param("b", BULK).param("h", hearingId).param("t", slot).update();
        jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :t WHERE hearing_id = :h")
                .param("t", slot).param("h", hearingId).update();
    }

    private PipelineRow claimOnly(final UUID hearingId) {
        return rows.claim("hooks-it", 10, Set.of(BULK)).stream()
                .filter(row -> row.ref().hearingId().equals(hearingId)).findFirst().orElseThrow();
    }

    private Rollup rollup() {
        return jdbc.sql("""
                        SELECT status, hearing_count, not_taken_count, done_count, failed_count
                        FROM bulk_resulting WHERE bulk_id = :b""")
                .param("b", BULK)
                .query((rs, rowNum) -> new Rollup(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                        rs.getInt(5)))
                .single();
    }

    @Test
    void the_default_beans_should_be_004s_and_the_poll_gate_open_once_started() {
        assertThat(pollGate).isInstanceOf(ReadinessPollGate.class);
        assertThat(pollGate.open()).isTrue();
        assertThat(pipelineObserver).isInstanceOf(NoOpPipelineObserver.class);
        assertThat(callObserver).isInstanceOf(NoOpCallObserver.class);
    }

    @Test
    void every_claim_should_be_reported_in_its_transaction_with_its_kind() {
        PipelineRows.row(jdbc, first, "PENDING", null, "");
        PipelineRows.row(jdbc, resumed, "IN_PROGRESS", "DRAFT_SAVED", "");
        holdSlot(resumed, 2);
        PipelineRows.row(jdbc, retaken, "IN_PROGRESS", "DRAFT_SAVED",
                "claim_token = gen_random_uuid(), claim_owner = 'gone', claim_expires_at = now() - interval '1 second',"
                        + " claim_deadline_at = now() - interval '30 seconds'");
        holdSlot(retaken, 3);

        assertThat(rows.claim("hooks-it", 10, Set.of(BULK))).hasSize(3);

        final List<Call> claims = recording.named("claimed");
        assertThat(claims).hasSize(3).allSatisfy(call -> {
            assertThat(call.inTransaction()).isTrue();
            assertThat(call.args().get(0)).isEqualTo(BATCH);
            assertThat(call.args().get(4)).isInstanceOf(OffsetDateTime.class);
        });
        assertThat(claims).extracting(call -> call.args().subList(1, 4)).containsExactlyInAnyOrder(
                List.of(first, ClaimKind.FIRST, false), List.of(resumed, ClaimKind.RESUME, true),
                List.of(retaken, ClaimKind.EXPIRED_RETAKEN, true));
    }

    @Nested
    @DisplayName("Final moves and roll-ups")
    class FinalMoves {

        @Test
        void a_final_move_should_be_reported_in_its_transaction_with_the_roll_up_it_changed() {
            PipelineRows.row(jdbc, first, "PENDING", null, "failure_detail = '" + DETAIL + "'");
            final PipelineRow row = claimOnly(first);
            final Rollup before = rollup();

            assertThat(rows.finish(row, row.rowVersion(), FinalOutcome.DEPENDENCY_UNAVAILABLE, null)).isTrue();

            assertThat(recording.named("finalMove")).singleElement().satisfies(call -> {
                assertThat(call.inTransaction()).isTrue();
                assertThat(call.args()).containsExactly(new StatusChange(StatusChange.WORKER, BATCH, first,
                        "IN_PROGRESS", "TECHNICAL_FAILURE", null, 1, null, "DEPENDENCY_UNAVAILABLE", DETAIL));
            });
            assertThat(recording.named("batchRolledUp")).singleElement().satisfies(call -> {
                assertThat(call.inTransaction()).isTrue();
                assertThat(call.args().subList(0, 4)).containsExactly(BATCH, before, rollup(),
                        Map.of("TECHNICAL_FAILURE", 1));
                assertThat(call.args().get(4)).isInstanceOf(OffsetDateTime.class);
            });
            assertThat(rollup().status()).isEqualTo("FAILED");
        }

        @Test
        void a_roll_up_that_changes_nothing_should_not_be_reported() {
            PipelineRows.row(jdbc, first, "PENDING", null, "");
            PipelineRows.row(jdbc, resumed, "PENDING", null, "next_attempt_at = now() + interval '1 hour'");
            jdbc.sql("UPDATE bulk_resulting SET hearing_count = 2, failed_count = 1 WHERE bulk_id = :b")
                    .param("b", BULK).update();
            final PipelineRow row = claimOnly(first);
            final Rollup before = rollup();

            assertThat(rows.finish(row, row.rowVersion(), FinalOutcome.DEPENDENCY_UNAVAILABLE, null)).isTrue();

            assertThat(rollup()).as("one row failed, one still open: the batch already said so").isEqualTo(before);
            assertThat(recording.named("finalMove")).hasSize(1);
            assertThat(recording.named("batchRolledUp")).isEmpty();
        }

        @Test
        void a_move_to_shared_elsewhere_should_be_reported() {
            PipelineRows.row(jdbc, first, "PENDING", null, "");
            final PipelineRow row = claimOnly(first);

            assertThat(rows.finishShared(row, row.rowVersion(), null, null)).isTrue();

            assertThat(recording.named("finalMove")).singleElement().extracting(call -> call.args().getFirst())
                    .isEqualTo(new StatusChange(StatusChange.WORKER, BATCH, first, "IN_PROGRESS", "SHARED_ELSEWHERE",
                            null, 1, null, null, null));
        }

        @Test
        void a_resumed_attempt_not_shown_as_the_batchs_draft_should_report_its_final_move_and_roll_up_not_a_claim() {
            PipelineRows.row(jdbc, resumed, "IN_PROGRESS", "DRAFT_SAVED", "attempt = 2, version_read = 3");
            holdSlot(resumed, 2);
            final Rollup before = rollup();

            assertThat(rows.claim("hooks-it", 10, Set.of(BULK))).isEmpty();

            assertThat(recording.named("claimed")).isEmpty();
            assertThat(recording.named("finalMove")).singleElement().satisfies(call -> {
                assertThat(call.inTransaction()).isTrue();
                assertThat(call.args()).containsExactly(new StatusChange(StatusChange.WORKER, BATCH, resumed,
                        "IN_PROGRESS", "DRAFT_IN_PROGRESS", Step.DRAFT_SAVED, 2, null, null, null));
            });
            assertThat(recording.named("batchRolledUp")).singleElement().satisfies(call -> {
                assertThat(call.inTransaction()).isTrue();
                assertThat(call.args().subList(0, 4)).containsExactly(BATCH, before, rollup(),
                        Map.of("DRAFT_IN_PROGRESS", 1));
            });
        }

        @Test
        void a_move_to_success_should_be_reported_without_a_sharer() {
            PipelineRows.row(jdbc, first, "PENDING", null, "");
            final PipelineRow row = claimOnly(first);

            assertThat(rows.finishSuccess(row, row.rowVersion(), LocalDate.of(2026, 12, 1)))
                    .isTrue();

            assertThat(recording.named("finalMove")).singleElement().extracting(call -> call.args().getFirst())
                    .isEqualTo(new StatusChange(StatusChange.WORKER, BATCH, first, "IN_PROGRESS", "SUCCESS",
                            null, 1, null, null, null));
        }

        @Test
        void a_move_to_success_on_a_british_summer_time_day_should_record_its_start_in_london() {
            PipelineRows.row(jdbc, first, "PENDING", null, "");
            final PipelineRow row = claimOnly(first);
            assertThat(rows.finishSuccess(row, row.rowVersion(), LocalDate.of(2026, 7, 1))).isTrue();

            assertThat(jdbc.sql("""
                            SELECT status, shared_by, shared_at = TIMESTAMPTZ '2026-06-30 23:00:00+00' AS london_midnight
                            FROM bulk_resulting_hearing WHERE hearing_id = :h""").param("h", first).query().singleRow())
                    .containsEntry("status", "SUCCESS").containsEntry("shared_by", PipelineRows.USER)
                    .containsEntry("london_midnight", true);
        }

        @Test
        void a_move_to_success_should_record_the_batchs_submitter_and_the_start_of_the_shared_day() {
            PipelineRows.row(jdbc, first, "PENDING", null, "");
            final PipelineRow row = claimOnly(first);

            assertThat(rows.finishSuccess(row, row.rowVersion(), LocalDate.of(2026, 12, 1))).isTrue();

            assertThat(jdbc.sql("""
                            SELECT status, shared_by,
                                   shared_at = TIMESTAMP '2026-12-01 00:00' AT TIME ZONE 'Europe/London' AS day_start
                            FROM bulk_resulting_hearing WHERE hearing_id = :h""").param("h", first).query().singleRow())
                    .containsEntry("status", "SUCCESS").containsEntry("shared_by", PipelineRows.USER)
                    .containsEntry("day_start", true);
        }

        @Test
        void a_finish_to_success_should_be_refused_with_nothing_written_or_reported() {
            PipelineRows.row(jdbc, first, "PENDING", null, "");
            final PipelineRow row = claimOnly(first);

            assertThatThrownBy(() -> rows.finish(row, row.rowVersion(), FinalOutcome.SUCCESS, null))
                    .as("SUCCESS goes through finishSuccess, with its sharer and day")
                    .isInstanceOf(IllegalArgumentException.class);

            assertThat(PipelineRows.read(jdbc, first)).containsEntry("status", "IN_PROGRESS");
            assertThat(recording.named("finalMove")).isEmpty();
        }

        @Test
        void a_finish_to_any_outcome_whose_status_is_success_should_be_refused_with_nothing_written() {
            PipelineRows.row(jdbc, first, "PENDING", null, "");
            final PipelineRow row = claimOnly(first);

            assertThatThrownBy(() -> rows.finish(row, row.rowVersion(), new FinalOutcome("SUCCESS", "PARTLY_SHARED"),
                    null)).as("SUCCESS with a code").isInstanceOf(IllegalArgumentException.class);

            assertThat(PipelineRows.read(jdbc, first)).containsEntry("status", "IN_PROGRESS");
            assertThat(recording.named("finalMove")).isEmpty();
        }

        @Test
        void a_lost_final_move_should_report_nothing() {
            PipelineRows.row(jdbc, first, "PENDING", null, "");
            final PipelineRow row = claimOnly(first);

            assertThat(rows.finish(row, row.rowVersion() + 1, FinalOutcome.DEPENDENCY_UNAVAILABLE, null)).isFalse();

            assertThat(recording.named("finalMove")).isEmpty();
            assertThat(recording.named("batchRolledUp")).isEmpty();
        }

        @Test
        void the_permission_sweep_should_report_each_row_it_withdraws_and_one_roll_up() {
            PipelineRows.row(jdbc, first, "PENDING", null, "");
            PipelineRows.row(jdbc, resumed, "PENDING", null, "next_attempt_at = now() + interval '1 hour'");
            final PipelineRow row = claimOnly(first);
            final String detail = "step=read;dependency=usersgroups;failure=permission-withdrawn";

            assertThat(rows.withdrawPermission(row, detail)).isEqualTo(2);

            assertThat(recording.named("finalMove")).allSatisfy(call -> assertThat(call.inTransaction()).isTrue())
                    .extracting(call -> call.args().getFirst()).containsExactlyInAnyOrder(
                            new StatusChange(StatusChange.WORKER, BATCH, first, "IN_PROGRESS", "NOT_ELIGIBLE", null, 1,
                                    null, "PERMISSION_WITHDRAWN", detail),
                            new StatusChange(StatusChange.WORKER, BATCH, resumed, "PENDING", "NOT_ELIGIBLE", null, 1,
                                    null, "PERMISSION_WITHDRAWN", detail));
            assertThat(recording.named("batchRolledUp")).hasSize(1);
        }

        @Test
        void the_template_pass_should_report_each_row_it_moves_and_one_roll_up() {
            PipelineRows.row(jdbc, first, "PENDING", null, "");
            PipelineRows.row(jdbc, resumed, "PENDING", null, "failure_detail = '" + DETAIL + "'");

            assertThat(rows.failTemplateLink(BULK)).isEqualTo(2);

            assertThat(recording.named("finalMove")).allSatisfy(call -> assertThat(call.inTransaction()).isTrue())
                    .extracting(call -> call.args().getFirst()).containsExactlyInAnyOrder(
                            new StatusChange(StatusChange.WORKER, BATCH, first, "PENDING", "TECHNICAL_FAILURE", null, 1,
                                    null, "TEMPLATE_LINK", null),
                            new StatusChange(StatusChange.WORKER, BATCH, resumed, "PENDING", "TECHNICAL_FAILURE", null,
                                    1, null, "TEMPLATE_LINK", DETAIL));
            assertThat(recording.named("batchRolledUp")).singleElement()
                    .satisfies(call -> assertThat(call.args().get(3)).isEqualTo(Map.of("TECHNICAL_FAILURE", 2)));
        }
    }

    @Test
    void a_step_is_carried_on_the_status_change() {
        PipelineRows.row(jdbc, first, "IN_PROGRESS", "ATTENDANCE_SENT", "");
        final PipelineRow row = claimOnly(first);

        assertThat(rows.finish(row, row.rowVersion(), FinalOutcome.NOT_PERMITTED, "step=att;status=403")).isTrue();

        assertThat(recording.named("finalMove")).singleElement().extracting(call -> call.args().getFirst())
                .isEqualTo(new StatusChange(StatusChange.WORKER, BATCH, first, "IN_PROGRESS", "NOT_ELIGIBLE",
                        Step.ATTENDANCE_SENT, 1, null, "NOT_PERMITTED", "step=att;status=403"));
    }
}

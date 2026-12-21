package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D1;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D2;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.USER;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.batch.OutcomeRollup;
import uk.gov.hmcts.cp.bulkresulting.events.Decision;
import uk.gov.hmcts.cp.bulkresulting.events.HearingRowState;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEventKey;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeBatchFacts;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeRules;
import uk.gov.hmcts.cp.bulkresulting.events.persistence.JdbcOutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpOutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * What the applying transaction reads (T004): the row's columns the save, share and STATE "207" rules
 * need and the batch's facts, against a Flyway-migrated Postgres; and the public roll-up entry 005's
 * final changes go through, with 004's lock order and rule. All values are synthetic.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class JdbcOutcomeTransactionsIT {

    private static final String SAVED = "public.hearing.draft-result-saved";
    private static final UUID BATCH_REF = UUID.fromString("e0000000-0000-4000-8000-000000000001");
    private static final UUID OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    private static final OffsetDateTime STARTED = OffsetDateTime.parse("2026-12-01T09:30:00Z");
    private static final OffsetDateTime FIRST_UNCONFIRMED = OffsetDateTime.parse("2026-12-01T09:00:00Z");
    private static final int SLOT = 3;

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void emptyStore() {
        PipelineRows.clear(jdbc);
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
        PipelineRows.batch(jdbc, "NOT_PRESENT");
        jdbc.sql("UPDATE bulk_resulting SET batch_ref = :r WHERE bulk_id = :b").param("r", BATCH_REF)
                .param("b", BULK).update();
    }

    private void holdSlot(final UUID hearing) {
        jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :s")
                .param("b", BULK).param("h", hearing).param("s", SLOT).update();
        jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :s WHERE hearing_id = :h").param("s", SLOT)
                .param("h", hearing).update();
    }

    private KeptEventKey keepSaved(final UUID hearing) {
        final UUID eventId = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO bulk_event_inbox (event_id, event_name, correlation_id, bulk_id, hearing_id,
                                                      hearing_day, attempt, step)
                        VALUES (:e, :n, :c, :b, :h, DATE '2026-12-01', 1, 'save')""")
                .param("e", eventId).param("n", SAVED).param("c", PipelineRows.saveId(hearing)).param("b", BULK)
                .param("h", hearing).update();
        return new KeptEventKey(eventId, SAVED);
    }

    private static String shareId(final UUID hearing, final int attempt) {
        return BULK + ":" + hearing + ":" + PipelineRows.DAY + ":" + attempt + ":share";
    }

    @Test
    void the_row_as_the_applying_transaction_reads_it_should_carry_what_the_new_rules_need() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "DRAFT_SENT", "command_correlation_id = '"
                + PipelineRows.saveId(hearing) + "', version_read = 4, share_correlation_ids = ARRAY['"
                + shareId(hearing, 1) + "', '" + shareId(hearing, 2) + "'], step_started_at = TIMESTAMPTZ '"
                + STARTED + "', first_unconfirmed_at = TIMESTAMPTZ '" + FIRST_UNCONFIRMED + "', attempt = 2");
        holdSlot(hearing);
        final KeptEventKey key = keepSaved(hearing);
        final List<HearingRowState> seen = new ArrayList<>();
        final JdbcOutcomeTransactions transactions = new JdbcOutcomeTransactions(jdbc,
                new TransactionTemplate(transactionManager), Duration.ofMinutes(1), new NoOpOutcomeEventObserver(),
                Clock.systemUTC());

        final OutcomeTransactions.Result result = transactions.applyOnce(key, (event, row) -> {
            seen.add(row);
            return new Decision.Wait(OutcomeRules.AWAITING_COMMAND);
        });

        assertThat(result).isEqualTo(OutcomeTransactions.Result.DONE);
        final HearingRowState row = seen.getFirst();
        assertThat(row.shareCorrelationIds()).containsExactly(shareId(hearing, 1), shareId(hearing, 2));
        assertThat(row.versionRead()).isEqualTo(4);
        assertThat(row.inflightSlot()).isEqualTo(SLOT);
        assertThat(row.stepStartedAt()).isAtSameInstantAs(STARTED);
        assertThat(row.firstUnconfirmedAt()).isAtSameInstantAs(FIRST_UNCONFIRMED);
        assertThat(row.readTargets().offenceIds()).containsExactly(OFFENCE);
        assertThat(row.readTargets().cases().get(1).defendants())
                .containsExactly(new ReadTargets.DefendantTargets(D2, D2, List.of()),
                        new ReadTargets.DefendantTargets(D1, null, List.of()));
        assertThat(row.batch()).isEqualTo(new OutcomeBatchFacts(USER, LocalDate.of(2026, 12, 1), "IN_PROGRESS", 1,
                BATCH_REF));
    }

    @Test
    void a_row_not_yet_sent_anything_should_read_with_no_share_ids_slot_or_times() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "PENDING", null, "read_targets = NULL");
        final KeptEventKey key = keepSaved(hearing);
        final List<HearingRowState> seen = new ArrayList<>();

        new JdbcOutcomeTransactions(jdbc, new TransactionTemplate(transactionManager), Duration.ofMinutes(1),
                new NoOpOutcomeEventObserver(), Clock.systemUTC())
                .applyOnce(key, (event, row) -> {
                    seen.add(row);
                    return new Decision.Wait(OutcomeRules.AWAITING_COMMAND);
                });

        final HearingRowState row = seen.getFirst();
        assertThat(row.shareCorrelationIds()).isEmpty();
        assertThat(row.versionRead()).isNull();
        assertThat(row.inflightSlot()).isNull();
        assertThat(row.stepStartedAt()).isNull();
        assertThat(row.firstUnconfirmedAt()).isNull();
        assertThat(row.readTargets()).isNull();
        assertThat(row.batch().batchRef()).isEqualTo(BATCH_REF);
    }

    @Test
    void the_public_roll_up_entry_should_lock_free_the_slot_held_and_roll_the_batch_up() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "SHARE_SENT", "");
        holdSlot(hearing);
        final OutcomeRollup rollup = new OutcomeRollup(jdbc, new NoOpPipelineObserver());

        final Boolean held = new TransactionTemplate(transactionManager).execute(status -> {
            final boolean slot = rollup.lockBatchAndSlot(BULK, hearing);
            jdbc.sql("UPDATE bulk_resulting_hearing SET status = 'SUCCESS', inflight_slot = NULL, "
                    + "next_attempt_at = NULL WHERE hearing_id = :h").param("h", hearing).update();
            rollup.freeSlotAndRollUp(BULK, hearing, slot);
            return slot;
        });

        assertThat(held).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                .single()).isZero();
        assertThat(batch()).containsEntry("status", "COMPLETED").containsEntry("done_count", 1)
                .containsEntry("failed_count", 0);
    }

    @Test
    void the_public_roll_up_entry_with_no_slot_held_should_roll_up_only() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "UNCONFIRMED", "SHARE_SENT", "next_attempt_at = NULL");
        final OutcomeRollup rollup = new OutcomeRollup(jdbc, new NoOpPipelineObserver());

        final Boolean held = new TransactionTemplate(transactionManager).execute(status -> {
            final boolean slot = rollup.lockBatchAndSlot(BULK, hearing);
            jdbc.sql("UPDATE bulk_resulting_hearing SET status = 'NOT_ELIGIBLE', failure_code = 'SHARE_RESULTS_FAILED'"
                    + " WHERE hearing_id = :h").param("h", hearing).update();
            rollup.freeSlotAndRollUp(BULK, hearing, slot);
            return slot;
        });

        assertThat(held).isFalse();
        assertThat(batch()).containsEntry("status", "FAILED").containsEntry("done_count", 0)
                .containsEntry("failed_count", 1);
    }

    private JdbcOutcomeTransactions observed(final OutcomeEventObserver observer) {
        return new JdbcOutcomeTransactions(jdbc, new TransactionTemplate(transactionManager), Duration.ofMinutes(1),
                observer, Clock.fixed(STARTED.plusSeconds(75).toInstant(), ZoneOffset.UTC));
    }

    private int owners(final UUID hearing) {
        return jdbc.sql("SELECT count(*) FROM bulk_draft_owner WHERE hearing_id = :h").param("h", hearing)
                .query(Integer.class).single();
    }

    @Test
    void each_confirmation_should_tell_the_observer_its_step_and_the_time_since_the_step_started() {
        final UUID saving = UUID.randomUUID();
        final UUID attending = UUID.randomUUID();
        PipelineRows.row(jdbc, saving, "IN_PROGRESS", "DRAFT_SENT", "command_correlation_id = '"
                + PipelineRows.saveId(saving) + "', step_started_at = TIMESTAMPTZ '" + STARTED + "'");
        PipelineRows.row(jdbc, attending, "IN_PROGRESS", "ATTENDANCE_SENT", "pending_defendant_id = '" + D1 + "'");
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);
        final JdbcOutcomeTransactions transactions = observed(observer);

        assertThat(transactions.applyOnce(keepSaved(saving),
                (event, row) -> new Decision.ConfirmSave(row.rowVersion(), 1))).isEqualTo(OutcomeTransactions.Result.DONE);
        assertThat(transactions.applyOnce(keepSaved(attending),
                (event, row) -> new Decision.ConfirmAttendance(D1, row.rowVersion())))
                .isEqualTo(OutcomeTransactions.Result.DONE);

        verify(observer).confirmationApplied(Step.DRAFT_SENT, Duration.ofSeconds(75));
        verify(observer).confirmationApplied(Step.ATTENDANCE_SENT, null);
        assertThat(owners(saving)).isOne();
    }

    @Test
    void a_save_confirmation_or_ownership_write_judged_on_a_row_since_changed_should_be_lost_and_write_nothing() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "DRAFT_SENT", "command_correlation_id = '"
                + PipelineRows.saveId(hearing) + "'");
        final KeptEventKey key = keepSaved(hearing);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);
        final JdbcOutcomeTransactions transactions = observed(observer);

        assertThat(transactions.applyOnce(key, (event, row) -> new Decision.ConfirmSave(row.rowVersion() - 1, 1)))
                .isEqualTo(OutcomeTransactions.Result.LOST);
        assertThat(transactions.applyOnce(key, (event, row) -> new Decision.RecordOwnership(OutcomeRules.ROW_MOVED_ON,
                row.rowVersion() - 1, 1))).isEqualTo(OutcomeTransactions.Result.LOST);

        assertThat(owners(hearing)).isZero();
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("step", "DRAFT_SENT");
        assertThat(jdbc.sql("SELECT state FROM bulk_event_inbox WHERE event_id = :e").param("e", key.eventId())
                .query(String.class).single()).isEqualTo("RECEIVED");
        verifyNoInteractions(observer);
    }

    @Test
    void a_lost_attendance_confirmation_should_not_tell_the_observer_and_should_be_judged_again() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "ATTENDANCE_SENT", "pending_defendant_id = '" + D1
                + "', step_started_at = TIMESTAMPTZ '" + STARTED + "'");
        final Map<String, Object> before = PipelineRows.read(jdbc, hearing);
        final KeptEventKey key = keepSaved(hearing);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);
        final JdbcOutcomeTransactions transactions = observed(observer);

        assertThat(transactions.applyOnce(key, (event, row) -> new Decision.ConfirmAttendance(D1, row.rowVersion() - 1)))
                .isEqualTo(OutcomeTransactions.Result.LOST);

        verifyNoInteractions(observer);
        assertThat(PipelineRows.read(jdbc, hearing)).isEqualTo(before);
        assertThat(jdbc.sql("SELECT state FROM bulk_event_inbox WHERE event_id = :e").param("e", key.eventId())
                .query(String.class).single()).isEqualTo("RECEIVED");

        assertThat(transactions.applyOnce(key, (event, row) -> new Decision.ConfirmAttendance(D1, row.rowVersion())))
                .as("judged again from a fresh read").isEqualTo(OutcomeTransactions.Result.DONE);
        verify(observer).confirmationApplied(Step.ATTENDANCE_SENT, Duration.ofSeconds(75));
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("confirmed", D1.toString());
    }

    @Test
    void an_ownership_write_should_change_no_row_and_mark_the_event_applied_with_its_reason() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "NOT_SHARED", "DRAFT_SENT", "command_correlation_id = '"
                + PipelineRows.saveId(hearing) + "'");
        final Object version = PipelineRows.read(jdbc, hearing).get("row_version");
        final KeptEventKey key = keepSaved(hearing);

        assertThat(observed(mock(OutcomeEventObserver.class)).applyOnce(key, (event, row) ->
                new Decision.RecordOwnership(OutcomeRules.ROW_FINAL, row.rowVersion(), 5)))
                .isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(jdbc.sql("SELECT version_written FROM bulk_draft_owner WHERE hearing_id = :h").param("h", hearing)
                .query(Integer.class).list()).containsExactly(5);
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("row_version", version);
        assertThat(jdbc.sql("SELECT state || ':' || reason FROM bulk_event_inbox WHERE event_id = :e")
                .param("e", key.eventId()).query(String.class).single()).isEqualTo("APPLIED:ROW_FINAL");
    }

    private Map<String, Object> batch() {
        return jdbc.sql("SELECT status, done_count, failed_count FROM bulk_resulting WHERE bulk_id = :b")
                .param("b", BULK).query().singleRow();
    }
}

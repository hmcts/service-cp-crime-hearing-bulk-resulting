package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D1;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D2;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.USER;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Supplier;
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
import uk.gov.hmcts.cp.bulkresulting.events.EventIntake;
import uk.gov.hmcts.cp.bulkresulting.events.HearingRowState;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEvent;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEventKey;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeBatchFacts;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeEventApplier;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeRules;
import uk.gov.hmcts.cp.bulkresulting.events.ReceivedEvent;
import uk.gov.hmcts.cp.bulkresulting.events.SharedReadClaim;
import uk.gov.hmcts.cp.bulkresulting.events.jms.EnvelopeReader;
import uk.gov.hmcts.cp.bulkresulting.events.persistence.JdbcKeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.persistence.JdbcOutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.events.persistence.TransientLockRetry;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpOutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpTerminationPoints;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.events.port.TerminationPoints;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingQueries;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.StatusChange;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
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
    private static final String SUCCESS = "public.events.hearing.hearing-resulted-success";
    private static final String MANAGE = "public.hearing.manage-results-failed";
    private static final UUID BATCH_REF = UUID.fromString("e0000000-0000-4000-8000-000000000001");
    private static final UUID OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    private static final OffsetDateTime STARTED = OffsetDateTime.parse("2026-12-01T09:30:00Z");
    private static final OffsetDateTime FIRST_UNCONFIRMED = OffsetDateTime.parse("2026-12-01T09:00:00Z");
    private static final int SLOT = 3;
    private static final String SAVE_DETAIL = "step=save;attempt=1;event=manage-results-failed";
    /** A sharer and shared time seeded on a row, to show a write leaves or replaces them. */
    private static final String PRIOR_SHARER = ", shared_by = 'c0000000-0000-4000-8000-000000000009', "
            + "shared_at = TIMESTAMPTZ '2026-11-01 08:00:00+00'";
    private static final UUID PRIOR_SHARED_BY = UUID.fromString("c0000000-0000-4000-8000-000000000009");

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
                new TransactionTemplate(transactionManager), Duration.ofMinutes(1), Duration.ofMinutes(1),
                new NoOpOutcomeEventObserver(), Clock.systemUTC(), new OutcomeRollup(jdbc, new NoOpPipelineObserver()));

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
                Duration.ofMinutes(1), new NoOpOutcomeEventObserver(), Clock.systemUTC(), new OutcomeRollup(jdbc, new NoOpPipelineObserver()))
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
    void an_outcome_for_a_row_whose_batch_template_is_not_an_array_should_fail_only_that_application() {
        final UUID other = UUID.fromString("b0000000-0000-4000-8000-000000000002");
        final UUID otherRef = UUID.fromString("e0000000-0000-4000-8000-000000000002");
        jdbc.sql("""
                        INSERT INTO bulk_resulting (bulk_id, batch_ref, created_by, request_hash, court_centre_id,
                                                    hearing_day, hearing_date, template, attendance_type, court_clerk,
                                                    status, hearing_count, template_validation_mode)
                        SELECT :o, :r, created_by, request_hash, court_centre_id, hearing_day, hearing_date,
                               CAST('{"first": {"lineId": null}}' AS jsonb), attendance_type, court_clerk, status,
                               hearing_count, template_validation_mode
                        FROM bulk_resulting WHERE bulk_id = :b""")
                .param("o", other).param("r", otherRef).param("b", BULK).update();
        final UUID broken = UUID.randomUUID();
        final String brokenSave = other + ":" + broken + ":" + PipelineRows.DAY + ":1:save";
        PipelineRows.row(jdbc, broken, "IN_PROGRESS", "DRAFT_SENT", "bulk_id = '" + other
                + "', command_correlation_id = '" + brokenSave + "'");
        final UUID brokenEvent = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO bulk_event_inbox (event_id, event_name, correlation_id, bulk_id, hearing_id,
                                                      hearing_day, attempt, step)
                        VALUES (:e, :n, :c, :b, :h, DATE '2026-12-01', 1, 'save')""")
                .param("e", brokenEvent).param("n", SAVED).param("c", brokenSave).param("b", other)
                .param("h", broken).update();
        final UUID sound = UUID.randomUUID();
        PipelineRows.row(jdbc, sound, "IN_PROGRESS", "DRAFT_SENT", "command_correlation_id = '"
                + PipelineRows.saveId(sound) + "'");
        final KeptEventKey soundKey = keepSaved(sound);
        final JdbcOutcomeTransactions transactions = new JdbcOutcomeTransactions(jdbc,
                new TransactionTemplate(transactionManager), Duration.ofMinutes(1), Duration.ofMinutes(1),
                new NoOpOutcomeEventObserver(), Clock.systemUTC(), new OutcomeRollup(jdbc, new NoOpPipelineObserver()));
        final List<HearingRowState> judged = new ArrayList<>();
        final BiFunction<KeptEvent, HearingRowState, Decision> judge = (event, row) -> {
            judged.add(row);
            return new Decision.Wait(OutcomeRules.AWAITING_COMMAND);
        };
        final List<ILoggingEvent> lines;

        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            assertThatThrownBy(() -> transactions.applyOnce(new KeptEventKey(brokenEvent, SAVED), judge))
                    .as("the stored batch data named unreadable, not a database error")
                    .isInstanceOf(IllegalStateException.class);
            lines = capture.quietEvents();
        }

        assertThat(judged).as("never decided").isEmpty();
        assertThat(lines.stream().filter(line -> line.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage))
                .as("named once, by batch reference and column")
                .singleElement().asString()
                .contains("batch=" + otherRef).contains("column=bulk_resulting.template");
        assertThat(transactions.applyOnce(soundKey, judge)).as("another row's outcome still applied")
                .isEqualTo(OutcomeTransactions.Result.DONE);
        assertThat(judged).hasSize(1);
    }

    @Test
    void an_outcome_for_a_row_whose_batch_has_no_reference_and_a_template_not_an_array_should_name_its_bulk_id() {
        final UUID other = UUID.fromString("b0000000-0000-4000-8000-000000000003");
        jdbc.sql("""
                        INSERT INTO bulk_resulting (bulk_id, batch_ref, created_by, request_hash, court_centre_id,
                                                    hearing_day, hearing_date, template, attendance_type, court_clerk,
                                                    status, hearing_count, template_validation_mode)
                        SELECT :o, NULL, created_by, request_hash, court_centre_id, hearing_day, hearing_date,
                               CAST('"lines"' AS jsonb), attendance_type, court_clerk, status, hearing_count,
                               template_validation_mode
                        FROM bulk_resulting WHERE bulk_id = :b""")
                .param("o", other).param("b", BULK).update();
        final UUID broken = UUID.randomUUID();
        final String brokenSave = other + ":" + broken + ":" + PipelineRows.DAY + ":1:save";
        PipelineRows.row(jdbc, broken, "IN_PROGRESS", "DRAFT_SENT", "bulk_id = '" + other
                + "', command_correlation_id = '" + brokenSave + "'");
        final UUID brokenEvent = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO bulk_event_inbox (event_id, event_name, correlation_id, bulk_id, hearing_id,
                                                      hearing_day, attempt, step)
                        VALUES (:e, :n, :c, :b, :h, DATE '2026-12-01', 1, 'save')""")
                .param("e", brokenEvent).param("n", SAVED).param("c", brokenSave).param("b", other)
                .param("h", broken).update();
        final JdbcOutcomeTransactions transactions = new JdbcOutcomeTransactions(jdbc,
                new TransactionTemplate(transactionManager), Duration.ofMinutes(1), Duration.ofMinutes(1),
                new NoOpOutcomeEventObserver(), Clock.systemUTC(), new OutcomeRollup(jdbc, new NoOpPipelineObserver()));
        final List<ILoggingEvent> lines;

        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            assertThatThrownBy(() -> transactions.applyOnce(new KeptEventKey(brokenEvent, SAVED),
                    (event, row) -> new Decision.Wait(OutcomeRules.AWAITING_COMMAND)))
                    .isInstanceOf(IllegalStateException.class);
            lines = capture.quietEvents();
        }

        assertThat(lines.stream().filter(line -> line.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage))
                .as("named once, by the bulkId where there is no batch reference, and the column")
                .singleElement().asString()
                .contains("batch=" + other).contains("column=bulk_resulting.template");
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
                Duration.ofMinutes(1), observer, Clock.fixed(STARTED.plusSeconds(75).toInstant(), ZoneOffset.UTC),
                new OutcomeRollup(jdbc, new NoOpPipelineObserver()));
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

    /** A row waiting on its save, as 004 records it, with a share id recorded from an earlier try. */
    private void atTheSave(final UUID hearing, final String status, final String extra) {
        PipelineRows.row(jdbc, hearing, status, "DRAFT_SENT", "command_correlation_id = '"
                + PipelineRows.saveId(hearing) + "', share_correlation_ids = ARRAY['" + shareId(hearing, 1) + "']"
                + extra);
    }

    /** A row waiting on its save, claimed by a worker, due later. */
    private void claimedAtTheSave(final UUID hearing, final String status, final String extra) {
        atTheSave(hearing, status, ", claim_owner = 'w', claim_token = gen_random_uuid(), "
                + "claim_expires_at = now() + interval '2 minutes', claim_deadline_at = now() + interval '90 seconds', "
                + "next_attempt_at = now() + interval '1 minute'" + extra);
    }

    private Map<String, Object> unconfirmedTimes(final UUID hearing) {
        return jdbc.sql("""
                        SELECT first_unconfirmed_at = TIMESTAMPTZ '2026-12-01 09:00:00+00' AS first_kept,
                               first_unconfirmed_at IS NOT NULL AS first_set,
                               last_unconfirmed_at > now() - interval '1 minute' AS last_now
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    private String eventState(final KeptEventKey key) {
        return jdbc.sql("SELECT state || ':' || reason FROM bulk_event_inbox WHERE event_id = :e")
                .param("e", key.eventId()).query(String.class).single();
    }

    @Test
    void a_settle_should_free_the_slot_clear_the_claim_and_due_time_roll_the_batch_up_and_tell_the_observer() {
        final UUID hearing = UUID.randomUUID();
        claimedAtTheSave(hearing, "IN_PROGRESS", "");
        holdSlot(hearing);
        final KeptEventKey key = keepSaved(hearing);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);

        assertThat(observed(observer).applyOnce(key, (event, row) -> new Decision.Settle(row.rowVersion(),
                "NOT_ELIGIBLE", "SAVE_RESULTS_NOT_PERMITTED", SAVE_DETAIL, "STATE", "201")))
                .isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "NOT_ELIGIBLE")
                .containsEntry("failure_code", "SAVE_RESULTS_NOT_PERMITTED").containsEntry("failure_detail", SAVE_DETAIL)
                .containsEntry("step", "DRAFT_SENT").containsEntry("unclaimed", true).containsEntry("not_due", true)
                .containsEntry("command_correlation_id", PipelineRows.saveId(hearing))
                .containsEntry("share_ids", shareId(hearing, 1));
        assertThat(PipelineRows.read(jdbc, hearing).get("inflight_slot")).isNull();
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                .single()).isZero();
        assertThat(batch()).containsEntry("status", "FAILED").containsEntry("failed_count", 1);
        assertThat(eventState(key)).isEqualTo("APPLIED:CHANGED");
        verify(observer).finalChange(new StatusChange("event", new BulkRef(BULK, BATCH_REF), hearing, "IN_PROGRESS",
                "NOT_ELIGIBLE", Step.DRAFT_SENT, 1, null, "SAVE_RESULTS_NOT_PERMITTED", SAVE_DETAIL), "STATE", "201");
    }

    @Test
    void a_park_should_keep_the_step_free_the_slot_record_the_unconfirmed_times_and_leave_the_batch_open() {
        final UUID hearing = UUID.randomUUID();
        claimedAtTheSave(hearing, "IN_PROGRESS", "");
        holdSlot(hearing);
        final KeptEventKey key = keepSaved(hearing);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);

        assertThat(observed(observer).applyOnce(key, (event, row) -> new Decision.Park(row.rowVersion(),
                "CONFLICT_PENDING", SAVE_DETAIL))).isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "UNCONFIRMED")
                .containsEntry("failure_code", "CONFLICT_PENDING").containsEntry("failure_detail", SAVE_DETAIL)
                .containsEntry("step", "DRAFT_SENT").containsEntry("unclaimed", true).containsEntry("not_due", true)
                .containsEntry("command_correlation_id", PipelineRows.saveId(hearing))
                .containsEntry("share_ids", shareId(hearing, 1));
        assertThat(PipelineRows.read(jdbc, hearing).get("inflight_slot")).isNull();
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                .single()).isZero();
        assertThat(unconfirmedTimes(hearing)).containsEntry("first_set", true).containsEntry("last_now", true);
        assertThat(batch()).containsEntry("status", "IN_PROGRESS").containsEntry("failed_count", 0);
        assertThat(eventState(key)).isEqualTo("APPLIED:CHANGED");
        verify(observer).parked(new StatusChange("event", new BulkRef(BULK, BATCH_REF), hearing, "IN_PROGRESS",
                "UNCONFIRMED", Step.DRAFT_SENT, 1, null, "CONFLICT_PENDING", SAVE_DETAIL));
    }

    @Test
    void a_park_or_settle_of_an_expired_wait_unconfirmed_row_should_keep_its_first_unconfirmed_time() {
        final UUID parked = UUID.randomUUID();
        final UUID settled = UUID.randomUUID();
        final String expiredWait = ", next_attempt_at = NULL, first_unconfirmed_at = TIMESTAMPTZ '"
                + FIRST_UNCONFIRMED + "', last_unconfirmed_at = TIMESTAMPTZ '" + FIRST_UNCONFIRMED + "'";
        atTheSave(parked, "UNCONFIRMED", expiredWait);
        atTheSave(settled, "UNCONFIRMED", expiredWait);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);

        assertThat(observed(observer).applyOnce(keepSaved(parked), (event, row) -> new Decision.Park(row.rowVersion(),
                "CONFLICT_PENDING", SAVE_DETAIL))).isEqualTo(OutcomeTransactions.Result.DONE);
        assertThat(observed(observer).applyOnce(keepSaved(settled), (event, row) -> new Decision.Settle(
                row.rowVersion(), "TECHNICAL_FAILURE", "UNRECOGNISED_HEARING_ERROR", SAVE_DETAIL, null, null)))
                .isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(unconfirmedTimes(parked)).containsEntry("first_kept", true).containsEntry("last_now", true);
        assertThat(unconfirmedTimes(settled)).containsEntry("first_kept", true);
        assertThat(PipelineRows.read(jdbc, parked)).containsEntry("status", "UNCONFIRMED")
                .containsEntry("failure_code", "CONFLICT_PENDING");
        assertThat(PipelineRows.read(jdbc, settled)).containsEntry("status", "TECHNICAL_FAILURE");
        assertThat(batch()).containsEntry("status", "IN_PROGRESS").containsEntry("failed_count", 1);
        verify(observer).parked(new StatusChange("event", new BulkRef(BULK, BATCH_REF), parked, "UNCONFIRMED",
                "UNCONFIRMED", Step.DRAFT_SENT, 1, null, "CONFLICT_PENDING", SAVE_DETAIL));
        verify(observer).finalChange(new StatusChange("event", new BulkRef(BULK, BATCH_REF), settled, "UNCONFIRMED",
                "TECHNICAL_FAILURE", Step.DRAFT_SENT, 1, null, "UNRECOGNISED_HEARING_ERROR", SAVE_DETAIL), null, null);
    }

    @Test
    void a_settle_or_park_judged_on_a_row_since_changed_should_be_lost_and_write_nothing() {
        final UUID hearing = UUID.randomUUID();
        claimedAtTheSave(hearing, "IN_PROGRESS", "");
        holdSlot(hearing);
        final Map<String, Object> before = PipelineRows.read(jdbc, hearing);
        final KeptEventKey key = keepSaved(hearing);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);
        final JdbcOutcomeTransactions transactions = observed(observer);

        assertThat(transactions.applyOnce(key, (event, row) -> new Decision.Settle(row.rowVersion() - 1,
                "NOT_ELIGIBLE", "SAVE_RESULTS_NOT_PERMITTED", SAVE_DETAIL, "STATE", "201")))
                .isEqualTo(OutcomeTransactions.Result.LOST);
        assertThat(transactions.applyOnce(key, (event, row) -> new Decision.Park(row.rowVersion() - 1,
                "CONFLICT_PENDING", SAVE_DETAIL))).isEqualTo(OutcomeTransactions.Result.LOST);

        assertThat(PipelineRows.read(jdbc, hearing)).isEqualTo(before);
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                .single()).isOne();
        assertThat(batch()).containsEntry("status", "IN_PROGRESS").containsEntry("failed_count", 0);
        assertThat(jdbc.sql("SELECT state FROM bulk_event_inbox WHERE event_id = :e").param("e", key.eventId())
                .query(String.class).single()).isEqualTo("RECEIVED");
        verifyNoInteractions(observer);
    }

    /** A row at its share, both of its shares recorded as sent, in the given status. */
    private void atTheShare(final UUID hearing, final String status, final String extra) {
        PipelineRows.row(jdbc, hearing, status, "SHARE_SENT", "command_correlation_id = '" + shareId(hearing, 1)
                + "', share_correlation_ids = ARRAY['" + shareId(hearing, 1) + "'], next_attempt_at = NULL" + extra);
    }

    /** Whether the row still holds {@link #PRIOR_SHARER}'s sharer and time. */
    private boolean priorSharerKept(final UUID hearing) {
        return jdbc.sql("""
                        SELECT shared_by = :by AND shared_at = TIMESTAMPTZ '2026-11-01 08:00:00+00'
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("by", PRIOR_SHARED_BY).param("h", hearing).query(Boolean.class).single();
    }

    /** Who shared the row's hearing and whether its time is the kept event's receipt. */
    private Map<String, Object> sharedFacts(final UUID hearing) {
        return jdbc.sql("""
                        SELECT shared_by, shared_at = TIMESTAMPTZ '2026-12-01 10:15:00+00' AS at_receipt
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    private KeptEventKey keepSuccess(final UUID hearing) {
        final UUID eventId = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO bulk_event_inbox (event_id, event_name, correlation_id, bulk_id, hearing_id,
                                                      hearing_day, attempt, step, received_at)
                        VALUES (:e, :n, :c, :b, :h, DATE '2026-12-01', 1, 'share', TIMESTAMPTZ '2026-12-01 10:15:00+00')""")
                .param("e", eventId).param("n", SUCCESS).param("c", shareId(hearing, 1)).param("b", BULK)
                .param("h", hearing).update();
        return new KeptEventKey(eventId, SUCCESS);
    }

    @Test
    void a_late_success_should_make_the_row_success_clear_its_failure_and_roll_a_finished_batch_up_again() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "NOT_SHARED", ", failure_code = 'SYNTHETIC_GIVE_UP', failure_detail = '" + SAVE_DETAIL
                + "'");
        jdbc.sql("UPDATE bulk_resulting SET status = 'FAILED', failed_count = 1 WHERE bulk_id = :b").param("b", BULK)
                .update();
        final KeptEventKey key = keepSuccess(hearing);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);

        assertThat(observed(observer).applyOnce(key, (event, row) -> new Decision.LateSuccess(row.rowVersion())))
                .isEqualTo(OutcomeTransactions.Result.DONE);

        final Map<String, Object> row = PipelineRows.read(jdbc, hearing);
        assertThat(row).containsEntry("status", "SUCCESS").containsEntry("step", "SHARE_SENT")
                .containsEntry("unclaimed", true).containsEntry("not_due", true)
                .containsEntry("command_correlation_id", shareId(hearing, 1))
                .containsEntry("share_ids", shareId(hearing, 1));
        assertThat(row.get("failure_code")).isNull();
        assertThat(row.get("failure_detail")).isNull();
        assertThat(sharedFacts(hearing)).as("the submitter shared it, when bulk received the success")
                .containsEntry("shared_by", USER).containsEntry("at_receipt", true);
        assertThat(batch()).containsEntry("status", "COMPLETED").containsEntry("done_count", 1)
                .containsEntry("failed_count", 0);
        assertThat(eventState(key)).isEqualTo("APPLIED:CHANGED");
        verify(observer).lateSuccess(new StatusChange("event", new BulkRef(BULK, BATCH_REF), hearing, "NOT_SHARED",
                "SUCCESS", Step.SHARE_SENT, 1, null, null, null));
        verify(observer, never()).finalChange(any(), any(), any());
    }

    private void finished(final String status, final int done, final int failed) {
        jdbc.sql("UPDATE bulk_resulting SET status = :s, hearing_count = :n, done_count = :d, failed_count = :f "
                + "WHERE bulk_id = :b").param("s", status).param("n", done + failed).param("d", done)
                .param("f", failed).param("b", BULK).update();
    }

    @Test
    void a_late_success_on_a_partial_batch_should_recount_every_row_and_complete_it() {
        final UUID shared = UUID.randomUUID();
        final UUID late = UUID.randomUUID();
        atTheShare(shared, "SUCCESS", "");
        atTheShare(late, "NOT_SHARED", ", failure_code = 'SYNTHETIC_GIVE_UP'");
        finished("PARTIAL", 1, 1);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);

        assertThat(observed(observer).applyOnce(keepSuccess(late), (event, row) ->
                new Decision.LateSuccess(row.rowVersion()))).isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(PipelineRows.read(jdbc, late)).containsEntry("status", "SUCCESS");
        assertThat(batch()).containsEntry("status", "COMPLETED").containsEntry("done_count", 2)
                .containsEntry("failed_count", 0);
    }

    @Test
    void a_late_success_on_a_partial_batch_with_another_row_still_failed_should_stay_partial_recounted() {
        final UUID shared = UUID.randomUUID();
        final UUID late = UUID.randomUUID();
        final UUID failedRow = UUID.randomUUID();
        atTheShare(shared, "SUCCESS", "");
        atTheShare(late, "NOT_SHARED", ", failure_code = 'SYNTHETIC_GIVE_UP'");
        atTheShare(failedRow, "TECHNICAL_FAILURE", ", failure_code = 'UNRECOGNISED_HEARING_ERROR'");
        finished("PARTIAL", 1, 2);

        assertThat(observed(mock(OutcomeEventObserver.class)).applyOnce(keepSuccess(late), (event, row) ->
                new Decision.LateSuccess(row.rowVersion()))).isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(PipelineRows.read(jdbc, failedRow)).containsEntry("status", "TECHNICAL_FAILURE");
        assertThat(sharedFacts(late)).containsEntry("shared_by", USER).containsEntry("at_receipt", true);
        assertThat(sharedFacts(failedRow)).as("a failure records no sharer").containsEntry("shared_by", null);
        assertThat(batch()).containsEntry("status", "PARTIAL").containsEntry("done_count", 2)
                .containsEntry("failed_count", 1);
    }

    @Test
    void a_late_success_on_a_completed_batch_should_keep_it_completed_with_its_counts_recomputed() {
        final UUID shared = UUID.randomUUID();
        final UUID late = UUID.randomUUID();
        atTheShare(shared, "SUCCESS", "");
        atTheShare(late, "SHARED_ELSEWHERE", "");
        finished("COMPLETED", 2, 0);

        assertThat(observed(mock(OutcomeEventObserver.class)).applyOnce(keepSuccess(late), (event, row) ->
                new Decision.LateSuccess(row.rowVersion()))).isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(PipelineRows.read(jdbc, late)).containsEntry("status", "SUCCESS");
        assertThat(batch()).containsEntry("status", "COMPLETED").containsEntry("done_count", 2)
                .containsEntry("failed_count", 0);
    }

    @Test
    void a_late_success_on_a_shared_elsewhere_row_should_replace_who_shared_it_and_when() {
        final UUID late = UUID.randomUUID();
        atTheShare(late, "SHARED_ELSEWHERE", ", shared_by = 'c0000000-0000-4000-8000-000000000009', "
                + "shared_at = TIMESTAMPTZ '2026-12-01 00:00:00+00'");
        finished("COMPLETED", 1, 0);

        assertThat(observed(mock(OutcomeEventObserver.class)).applyOnce(keepSuccess(late), (event, row) ->
                new Decision.LateSuccess(row.rowVersion()))).isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(PipelineRows.read(jdbc, late)).containsEntry("status", "SUCCESS");
        assertThat(sharedFacts(late)).as("bulk's share replaces the other sharer and time, nothing cleared")
                .containsEntry("shared_by", USER).containsEntry("at_receipt", true);
    }

    @Test
    void a_late_success_on_an_expired_wait_unconfirmed_row_should_keep_its_first_time_and_close_the_batch() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "UNCONFIRMED", ", first_unconfirmed_at = TIMESTAMPTZ '" + FIRST_UNCONFIRMED
                + "', last_unconfirmed_at = TIMESTAMPTZ '" + FIRST_UNCONFIRMED + "'");
        final KeptEventKey key = keepSuccess(hearing);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);

        assertThat(observed(observer).applyOnce(key, (event, row) -> new Decision.LateSuccess(row.rowVersion())))
                .isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "SUCCESS");
        assertThat(PipelineRows.read(jdbc, hearing).get("failure_code")).isNull();
        assertThat(unconfirmedTimes(hearing)).containsEntry("first_kept", true);
        assertThat(batch()).containsEntry("status", "COMPLETED").containsEntry("done_count", 1)
                .containsEntry("failed_count", 0);
        assertThat(eventState(key)).isEqualTo("APPLIED:CHANGED");
        verify(observer).lateSuccess(new StatusChange("event", new BulkRef(BULK, BATCH_REF), hearing, "UNCONFIRMED",
                "SUCCESS", Step.SHARE_SENT, 1, null, null, null));
        verify(observer, never()).finalChange(any(), any(), any());
    }

    @Test
    void a_late_success_on_a_parked_row_should_keep_its_first_unconfirmed_time_and_close_the_batch() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "UNCONFIRMED", ", failure_code = 'CONFLICT_PENDING', first_unconfirmed_at = TIMESTAMPTZ '"
                + FIRST_UNCONFIRMED + "'");
        final KeptEventKey key = keepSuccess(hearing);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);

        assertThat(observed(observer).applyOnce(key, (event, row) -> new Decision.LateSuccess(row.rowVersion())))
                .isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "SUCCESS");
        assertThat(PipelineRows.read(jdbc, hearing).get("failure_code")).isNull();
        assertThat(unconfirmedTimes(hearing)).containsEntry("first_kept", true);
        assertThat(batch()).containsEntry("status", "COMPLETED").containsEntry("done_count", 1);
        verify(observer).lateSuccess(new StatusChange("event", new BulkRef(BULK, BATCH_REF), hearing, "UNCONFIRMED",
                "SUCCESS", Step.SHARE_SENT, 1, null, null, null));
    }

    @Test
    void a_success_settled_in_time_should_free_the_slot_and_tell_a_final_change_not_a_late_success() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", ", claim_owner = 'w', claim_token = gen_random_uuid(), "
                + "claim_expires_at = now() + interval '2 minutes', claim_deadline_at = now() + interval '90 seconds'");
        holdSlot(hearing);
        final KeptEventKey key = keepSuccess(hearing);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);

        assertThat(observed(observer).applyOnce(key, (event, row) -> new Decision.Settle(row.rowVersion(), "SUCCESS",
                null, null, null, null))).isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "SUCCESS").containsEntry("unclaimed", true);
        assertThat(sharedFacts(hearing)).as("the submitter shared it, when bulk received the success")
                .containsEntry("shared_by", USER).containsEntry("at_receipt", true);
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                .single()).isZero();
        assertThat(batch()).containsEntry("status", "COMPLETED").containsEntry("done_count", 1);
        verify(observer).finalChange(new StatusChange("event", new BulkRef(BULK, BATCH_REF), hearing, "IN_PROGRESS",
                "SUCCESS", Step.SHARE_SENT, 1, null, null, null), null, null);
        verify(observer, never()).lateSuccess(any());
    }

    @Test
    void a_success_settled_in_time_judged_on_a_row_since_changed_should_be_lost_and_write_no_sharer() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", PRIOR_SHARER);
        holdSlot(hearing);
        final KeptEventKey key = keepSuccess(hearing);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);

        assertThat(observed(observer).applyOnce(key, (event, row) -> new Decision.Settle(row.rowVersion() - 1,
                "SUCCESS", null, null, null, null))).isEqualTo(OutcomeTransactions.Result.LOST);

        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS");
        assertThat(priorSharerKept(hearing)).as("no sharer or shared time written").isTrue();
        assertThat(jdbc.sql("SELECT state FROM bulk_event_inbox WHERE event_id = :e").param("e", key.eventId())
                .query(String.class).single()).isEqualTo("RECEIVED");
        verifyNoInteractions(observer);
    }

    @Test
    void a_late_success_judged_on_a_row_since_changed_should_be_lost_and_write_nothing() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "NOT_SHARED", PRIOR_SHARER);
        jdbc.sql("UPDATE bulk_resulting SET status = 'FAILED', failed_count = 1 WHERE bulk_id = :b").param("b", BULK)
                .update();
        final Map<String, Object> before = PipelineRows.read(jdbc, hearing);
        final KeptEventKey key = keepSuccess(hearing);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);

        assertThat(observed(observer).applyOnce(key, (event, row) -> new Decision.LateSuccess(row.rowVersion() - 1)))
                .isEqualTo(OutcomeTransactions.Result.LOST);

        assertThat(PipelineRows.read(jdbc, hearing)).isEqualTo(before);
        assertThat(priorSharerKept(hearing)).as("no sharer or shared time written").isTrue();
        assertThat(batch()).containsEntry("status", "FAILED").containsEntry("failed_count", 1);
        assertThat(jdbc.sql("SELECT state FROM bulk_event_inbox WHERE event_id = :e").param("e", key.eventId())
                .query(String.class).single()).isEqualTo("RECEIVED");
        verifyNoInteractions(observer);
    }

    private KeptEventKey keepAllTargetsShared(final UUID hearing) {
        final UUID eventId = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO bulk_event_inbox (event_id, event_name, correlation_id, bulk_id, hearing_id,
                                                      hearing_day, attempt, step, error_type, error_code)
                        VALUES (:e, :n, :c, :b, :h, DATE '2026-12-01', 1, 'share', 'STATE', '207')""")
                .param("e", eventId).param("n", MANAGE).param("c", shareId(hearing, 1)).param("b", BULK)
                .param("h", hearing).update();
        return new KeptEventKey(eventId, MANAGE);
    }

    private Map<String, Object> claim(final KeptEventKey key) {
        return jdbc.sql("""
                        SELECT state, reason, read_claim_token,
                               next_apply_at > now() + interval '50 seconds' AS held_for_the_claim
                        FROM bulk_event_inbox WHERE event_id = :e""")
                .param("e", key.eventId()).query().singleRow();
    }

    private static UUID claimed(final JdbcOutcomeTransactions transactions, final KeptEventKey key) {
        final Optional<SharedReadClaim> claim = transactions.claimForRead(key);
        assertThat(claim).as("claimed").isPresent();
        return claim.get().token();
    }

    @Test
    void a_claim_for_the_207_read_should_hold_the_event_received_for_the_claim_and_name_the_read() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepAllTargetsShared(hearing);

        final Optional<SharedReadClaim> claim = observed(mock(OutcomeEventObserver.class)).claimForRead(key);

        assertThat(claim).isPresent();
        assertThat(claim.get().hearingId()).isEqualTo(hearing);
        assertThat(claim.get().hearingDay()).isEqualTo(LocalDate.of(2026, 12, 1));
        assertThat(claim.get().submitterId()).as("the batch's created_by").isEqualTo(USER);
        assertThat(claim(key)).containsEntry("state", "RECEIVED").containsEntry("reason", "READ_CLAIMED")
                .containsEntry("read_claim_token", claim.get().token()).containsEntry("held_for_the_claim", true);
    }

    @Test
    void a_second_claim_while_the_first_holds_should_be_refused_and_one_after_it_expired_taken() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));
        final UUID first = claimed(transactions, key);

        assertThat(transactions.claimForRead(key)).as("the first claim holds").isEmpty();
        assertThat(claim(key)).containsEntry("read_claim_token", first);

        jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now() - interval '1 second' WHERE event_id = :e")
                .param("e", key.eventId()).update();
        final Optional<SharedReadClaim> second = transactions.claimForRead(key);

        assertThat(second).as("the first claim expired").isPresent();
        assertThat(second.get().token()).isNotEqualTo(first);
    }

    @Test
    void a_claim_on_an_event_no_longer_received_should_be_refused() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepAllTargetsShared(hearing);
        jdbc.sql("UPDATE bulk_event_inbox SET state = 'APPLIED', reason = 'ROW_FINAL' WHERE event_id = :e")
                .param("e", key.eventId()).update();

        assertThat(observed(mock(OutcomeEventObserver.class)).claimForRead(key)).isEmpty();
    }

    @Test
    void a_recording_under_the_claim_should_apply_and_clear_the_token() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        holdSlot(hearing);
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));
        final UUID token = claimed(transactions, key);

        assertThat(transactions.recordWithAnswer(key, token, (event, row) -> new Decision.Park(row.rowVersion(),
                "ALL_TARGETS_SHARED_PENDING", "step=share;attempt=1;event=manage-results-failed")))
                .isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(claim(key)).containsEntry("state", "APPLIED").containsEntry("reason", "CHANGED")
                .containsEntry("read_claim_token", null);
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "UNCONFIRMED")
                .containsEntry("failure_code", "ALL_TARGETS_SHARED_PENDING").containsEntry("inflight_slot", null);
    }

    @Test
    void a_recording_whose_claim_no_longer_holds_should_write_nothing() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        final Map<String, Object> before = PipelineRows.read(jdbc, hearing);
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));
        final UUID token = claimed(transactions, key);

        assertThat(transactions.recordWithAnswer(key, UUID.randomUUID(), (event, row) -> new Decision.Settle(
                row.rowVersion(), "SUCCESS", null, null, null, null))).as("another application's token")
                .isEqualTo(OutcomeTransactions.Result.SKIPPED);

        assertThat(PipelineRows.read(jdbc, hearing)).isEqualTo(before);
        assertThat(claim(key)).containsEntry("state", "RECEIVED").containsEntry("read_claim_token", token);
    }

    /** Holds the failure count at its termination point until released, as a paused instance would. */
    private static final class PausedBeforeCount implements TerminationPoints {

        private final CountDownLatch pointReached = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        @Override
        public void reached(final Point point) {
            if (point == Point.BEFORE_FAILURE_COUNT) {
                pointReached.countDown();
                try {
                    released.await(30, TimeUnit.SECONDS);
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private int failureCount(final KeptEventKey key) {
        return jdbc.sql("SELECT failure_count FROM bulk_event_inbox WHERE event_id = :e").param("e", key.eventId())
                .query(Integer.class).single();
    }

    @Test
    void a_failure_count_under_an_expired_claim_should_leave_the_live_claim_taken_since_and_its_recording_alone()
            throws Exception {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        holdSlot(hearing);
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));
        final UUID expired = claimed(transactions, key);
        final PausedBeforeCount paused = new PausedBeforeCount();
        final JdbcKeptEventStore storeOfA = new JdbcKeptEventStore(jdbc, new TransactionTemplate(transactionManager),
                Duration.ofMinutes(1), 5, paused);
        try (ExecutorService instanceA = Executors.newSingleThreadExecutor()) {
            final Future<String> countOfA = instanceA.submit(() -> storeOfA.countFailure(key, Optional.of(expired)));
            assertThat(paused.pointReached.await(10, TimeUnit.SECONDS)).as("A paused before its count").isTrue();
            jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now() - interval '1 second' WHERE event_id = :e")
                    .param("e", key.eventId()).update();
            final UUID live = claimed(transactions, key);

            paused.released.countDown();

            assertThat(countOfA.get(10, TimeUnit.SECONDS)).isEqualTo(KeptEventStore.NOT_COUNTED);
            assertThat(claim(key)).containsEntry("state", "RECEIVED").containsEntry("read_claim_token", live);
            assertThat(failureCount(key)).isZero();
            assertThat(transactions.recordWithAnswer(key, live, (event, row) -> new Decision.Park(row.rowVersion(),
                    "ALL_TARGETS_SHARED_PENDING", "step=share;attempt=1;event=manage-results-failed")))
                    .isEqualTo(OutcomeTransactions.Result.DONE);
        } finally {
            paused.released.countDown();
        }
        assertThat(claim(key)).containsEntry("state", "APPLIED").containsEntry("reason", "CHANGED");
        assertThat(failureCount(key)).isZero();
    }

    @Test
    void a_failure_count_with_no_claim_held_should_count_only_when_no_live_claim_is_held() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));
        final JdbcKeptEventStore store = new JdbcKeptEventStore(jdbc, new TransactionTemplate(transactionManager),
                Duration.ofMinutes(1), 5);
        final UUID live = claimed(transactions, key);

        assertThat(store.countFailure(key, Optional.empty())).as("another application's live claim")
                .isEqualTo(KeptEventStore.NOT_COUNTED);
        assertThat(claim(key)).containsEntry("read_claim_token", live);
        assertThat(failureCount(key)).isZero();

        jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now() - interval '1 second' WHERE event_id = :e")
                .param("e", key.eventId()).update();
        assertThat(store.countFailure(key, Optional.empty())).as("the claim expired").isEqualTo("RECEIVED");
        assertThat(claim(key)).containsEntry("read_claim_token", null);
        assertThat(failureCount(key)).isOne();
    }

    @Test
    void a_failure_count_under_the_claim_still_held_should_count_and_clear_it() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final JdbcKeptEventStore store = new JdbcKeptEventStore(jdbc, new TransactionTemplate(transactionManager),
                Duration.ofMinutes(1), 5);
        final UUID held = claimed(observed(mock(OutcomeEventObserver.class)), key);

        assertThat(store.countFailure(key, Optional.of(held))).isEqualTo("RECEIVED");
        assertThat(claim(key)).containsEntry("read_claim_token", null).containsEntry("reason", "APPLY_FAILED");
        assertThat(failureCount(key)).isOne();
    }

    @Test
    void a_failure_count_with_no_claim_held_should_leave_a_wait_written_since_alone() {
        final UUID hearing = UUID.randomUUID();
        atTheSave(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepSaved(hearing);
        final JdbcKeptEventStore store = new JdbcKeptEventStore(jdbc, new TransactionTemplate(transactionManager),
                Duration.ofMinutes(1), 5);
        // This application's failure rolled back; another then judged the event to wait on its command.
        assertThat(observed(mock(OutcomeEventObserver.class)).applyOnce(key,
                (event, row) -> new Decision.Wait(OutcomeRules.AWAITING_COMMAND)))
                .isEqualTo(OutcomeTransactions.Result.DONE);
        final Map<String, Object> waiting = inbox(key);

        assertThat(store.countFailure(key, Optional.empty())).isEqualTo(KeptEventStore.NOT_COUNTED);

        assertThat(inbox(key)).isEqualTo(waiting).containsEntry("reason", OutcomeRules.AWAITING_COMMAND)
                .containsEntry("failure_count", 0).containsEntry("state", "RECEIVED");
    }

    @Test
    void a_second_failure_count_with_no_claim_held_should_not_count_the_failure_again() {
        final UUID hearing = UUID.randomUUID();
        atTheSave(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepSaved(hearing);
        final JdbcKeptEventStore store = new JdbcKeptEventStore(jdbc, new TransactionTemplate(transactionManager),
                Duration.ofMinutes(1), 5);

        assertThat(store.countFailure(key, Optional.empty())).isEqualTo("RECEIVED");
        assertThat(store.countFailure(key, Optional.empty())).as("a stale count, the event backing off")
                .isEqualTo(KeptEventStore.NOT_COUNTED);

        assertThat(failureCount(key)).isOne();
    }

    @Test
    void a_failure_counted_to_the_limit_on_a_row_whose_read_targets_cannot_be_read_should_stay_counted_and_logged() {
        final UUID hearing = UUID.randomUUID();
        atTheSave(hearing, "IN_PROGRESS", "");
        jdbc.sql("UPDATE bulk_resulting_hearing SET read_targets = CAST(:t AS jsonb) WHERE hearing_id = :h")
                .param("t", "[{\"caseId\": \"not-a-uuid\", \"defendants\": []}]").param("h", hearing).update();
        final KeptEventKey key = keepSaved(hearing);
        final JdbcKeptEventStore store = new JdbcKeptEventStore(jdbc, new TransactionTemplate(transactionManager),
                Duration.ofMinutes(1), 1);
        final List<ILoggingEvent> lines;

        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            assertThat(store.countFailure(key, Optional.empty())).isEqualTo("ERROR");
            lines = capture.quietEvents();
        }

        assertThat(inbox(key)).containsEntry("state", "ERROR").containsEntry("reason", "FAILED_REPEATEDLY")
                .containsEntry("failure_count", 1);
        final List<ILoggingEvent> found = about(lines, key);
        assertThat(found).as("the one line about the event, without the targets").hasSize(1);
        assertThat(found.getFirst().getLevel()).isEqualTo(Level.WARN);
        assertThat(found.getFirst().getFormattedMessage())
                .isEqualTo("Kept event in ERROR: event=" + SAVED + ", reason=FAILED_REPEATEDLY");
        assertThat(found.getFirst().getMDCPropertyMap()).containsEntry("hearingId", hearing.toString())
                .containsEntry("batchRef", BATCH_REF.toString());
    }

    @Test
    void a_failure_count_that_waits_past_its_lock_timeout_should_be_tried_again_and_counted_once() throws Exception {
        final UUID hearing = UUID.randomUUID();
        atTheSave(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepSaved(hearing);
        final AtomicInteger retries = new AtomicInteger();
        final CountDownLatch locked = new CountDownLatch(1);
        final CountDownLatch released = new CountDownLatch(1);
        final JdbcKeptEventStore store = new JdbcKeptEventStore(jdbc, new TransactionTemplate(transactionManager),
                Duration.ofMinutes(1), 5, new NoOpTerminationPoints(),
                new TransientLockRetry.Bounds(Duration.ofMillis(300), Duration.ofSeconds(10)),
                new TransientLockRetry(retry -> {
                    retries.incrementAndGet();
                    // The other transaction lets go during the pause, after the first try's lock wait.
                    released.countDown();
                    Thread.sleep(200);
                }));
        try (ExecutorService other = Executors.newSingleThreadExecutor()) {
            final Future<?> holding = other.submit(() -> new TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> {
                        jdbc.sql("SELECT 1 FROM bulk_event_inbox WHERE event_id = :e FOR UPDATE")
                                .param("e", key.eventId()).query(Integer.class).single();
                        locked.countDown();
                        try {
                            released.await(10, TimeUnit.SECONDS);
                        } catch (final InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

            assertThat(store.countFailure(key, Optional.empty())).isEqualTo("RECEIVED");
            holding.get(10, TimeUnit.SECONDS);
        } finally {
            released.countDown();
        }

        assertThat(retries).as("one retry after the 55P03").hasValue(1);
        assertThat(failureCount(key)).isOne();
    }

    @Test
    void a_receipt_waiting_on_an_uncommitted_receipt_of_the_same_key_should_fail_at_its_lock_timeout_and_be_thrown()
            throws Exception {
        final UUID hearing = UUID.randomUUID();
        atTheSave(hearing, "IN_PROGRESS", "");
        final UUID eventId = UUID.randomUUID();
        final JdbcKeptEventStore store = new JdbcKeptEventStore(jdbc, new TransactionTemplate(transactionManager),
                Duration.ofMinutes(1), 5, new NoOpTerminationPoints(),
                new TransientLockRetry.Bounds(Duration.ofMillis(300), Duration.ofSeconds(10)));
        final EventIntake intake = new EventIntake((bulkId, hearingId, day) -> true, store,
                mock(OutcomeEventApplier.class), new NoOpOutcomeEventObserver(), Clock.systemUTC(), Runnable::run);
        final ReceivedEvent received = EnvelopeReader.read("""
                {"_metadata": {"id": "%s", "name": "%s", "correlation": {"client": "%s"}}, "hearingId": "%s"}"""
                .formatted(eventId, SAVED, PipelineRows.saveId(hearing), hearing));
        final CountDownLatch inserted = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService other = Executors.newSingleThreadExecutor()) {
            final Future<?> receiving = other.submit(() -> new TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> {
                        jdbc.sql("""
                                        INSERT INTO bulk_event_inbox (event_id, event_name, correlation_id, bulk_id,
                                                                      hearing_id, hearing_day, attempt, step)
                                        VALUES (:e, :n, :c, :b, :h, DATE '2026-12-01', 1, 'save')""")
                                .param("e", eventId).param("n", SAVED).param("c", PipelineRows.saveId(hearing))
                                .param("b", BULK).param("h", hearing).update();
                        inserted.countDown();
                        try {
                            release.await(30, TimeUnit.SECONDS);
                        } catch (final InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        status.setRollbackOnly();
                    }));
            assertThat(inserted.await(10, TimeUnit.SECONDS)).isTrue();
            final long started = System.nanoTime();

            assertThatThrownBy(() -> intake.accept(received)).as("thrown to the listener, so redelivered")
                    .satisfies(thrown -> assertThat(TransientLockRetry.transientLockFailure(thrown)).isTrue());

            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
            release.countDown();
            receiving.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_event_inbox WHERE event_id = :e").param("e", eventId)
                .query(Integer.class).single()).as("nothing kept; the redelivery keeps it").isZero();
    }

    private Map<String, Object> inbox(final KeptEventKey key) {
        return jdbc.sql("SELECT state, reason, failure_count, next_apply_at, read_claim_token FROM bulk_event_inbox "
                + "WHERE event_id = :e").param("e", key.eventId()).query().singleRow();
    }

    private void notDueFor(final KeptEventKey key, final String interval) {
        jdbc.sql("UPDATE bulk_event_inbox SET reason = 'APPLY_FAILED', failure_count = 1, next_apply_at = now() + "
                        + "CAST(:i AS interval) WHERE event_id = :e").param("i", interval).param("e", key.eventId())
                .update();
    }

    @Test
    void an_event_backing_off_should_not_be_applied_until_it_is_due() {
        final UUID hearing = UUID.randomUUID();
        atTheSave(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepSaved(hearing);
        notDueFor(key, "1 minute");
        final Map<String, Object> before = PipelineRows.read(jdbc, hearing);
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));
        final List<HearingRowState> judged = new ArrayList<>();

        assertThat(transactions.applyOnce(key, (event, row) -> {
            judged.add(row);
            return new Decision.NoChange(OutcomeRules.ROW_MOVED_ON);
        })).isEqualTo(OutcomeTransactions.Result.SKIPPED);
        assertThat(judged).as("not judged while backing off").isEmpty();
        assertThat(eventState(key)).isEqualTo("RECEIVED:APPLY_FAILED");
        assertThat(failureCount(key)).isOne();
        assertThat(PipelineRows.read(jdbc, hearing)).isEqualTo(before);

        jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now() - interval '1 second' WHERE event_id = :e")
                .param("e", key.eventId()).update();
        assertThat(transactions.applyOnce(key, (event, row) -> new Decision.NoChange(OutcomeRules.ROW_MOVED_ON)))
                .isEqualTo(OutcomeTransactions.Result.DONE);
        assertThat(eventState(key)).isEqualTo("APPLIED:ROW_MOVED_ON");
        assertThat(failureCount(key)).isOne();
    }

    @Test
    void a_claim_for_the_read_on_an_event_backing_off_should_be_refused_until_it_is_due() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepAllTargetsShared(hearing);
        notDueFor(key, "1 minute");
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));

        assertThat(transactions.claimForRead(key)).as("backing off").isEmpty();
        assertThat(claim(key)).containsEntry("read_claim_token", null).containsEntry("reason", "APPLY_FAILED");

        jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now() - interval '1 second' WHERE event_id = :e")
                .param("e", key.eventId()).update();
        assertThat(transactions.claimForRead(key)).as("due").isPresent();
    }

    @Test
    void an_event_not_yet_due_under_a_read_claim_should_be_skipped_with_no_token_and_recorded_with_its_own() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));
        final UUID token = claimed(transactions, key);

        assertThat(transactions.applyOnce(key, (event, row) -> new Decision.NoChange(OutcomeRules.ROW_MOVED_ON)))
                .as("no token, the claim live").isEqualTo(OutcomeTransactions.Result.SKIPPED);
        assertThat(claim(key)).containsEntry("state", "RECEIVED").containsEntry("read_claim_token", token);
        assertThat(failureCount(key)).isZero();

        assertThat(transactions.recordWithAnswer(key, token, (event, row) -> new Decision.NoChange(
                OutcomeRules.ROW_MOVED_ON))).as("its own token before the deadline")
                .isEqualTo(OutcomeTransactions.Result.DONE);
        assertThat(claim(key)).containsEntry("state", "APPLIED").containsEntry("read_claim_token", null);
    }

    @Test
    void a_207_whose_row_settles_before_the_claim_should_be_claimed_never_read_and_applied_as_row_final() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final JdbcOutcomeTransactions real = observed(mock(OutcomeEventObserver.class));
        final OutcomeTransactions settledMeanwhile = new OutcomeTransactions() {
            private boolean judged;

            @Override
            public Result applyOnce(final KeptEventKey event,
                                    final BiFunction<KeptEvent, HearingRowState, Decision> judge) {
                final Result result = real.applyOnce(event, judge);
                if (!judged) {
                    judged = true;
                    jdbc.sql("UPDATE bulk_resulting_hearing SET status = 'SUCCESS', row_version = row_version + 1 "
                            + "WHERE hearing_id = :h").param("h", hearing).update();
                }
                return result;
            }

            @Override
            public Optional<SharedReadClaim> claimForRead(final KeptEventKey event) {
                return real.claimForRead(event);
            }

            @Override
            public Result recordWithAnswer(final KeptEventKey event, final UUID token,
                                           final BiFunction<KeptEvent, HearingRowState, Decision> judge) {
                return real.recordWithAnswer(event, token, judge);
            }
        };
        final HearingQueries queries = mock(HearingQueries.class);
        final KeptEventStore store = new JdbcKeptEventStore(jdbc, new TransactionTemplate(transactionManager),
                Duration.ofMinutes(1), 5);

        new OutcomeEventApplier(settledMeanwhile, store, new NoOpOutcomeEventObserver(), queries).apply(key);

        verifyNoInteractions(queries);
        assertThat(claim(key)).containsEntry("state", "APPLIED").containsEntry("reason", OutcomeRules.ROW_FINAL)
                .containsEntry("read_claim_token", null);
        assertThat(failureCount(key)).isZero();
    }

    @Test
    void a_claim_for_the_read_on_a_final_or_all_targets_shared_row_should_be_refused() {
        final UUID settled = UUID.randomUUID();
        final UUID parked = UUID.randomUUID();
        atTheShare(settled, "SUCCESS", "");
        atTheShare(parked, "UNCONFIRMED", ", failure_code = 'ALL_TARGETS_SHARED_PENDING'");
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));

        assertThat(transactions.claimForRead(keepAllTargetsShared(settled))).isEmpty();
        assertThat(transactions.claimForRead(keepAllTargetsShared(parked))).isEmpty();
    }

    @Test
    void a_claim_for_the_read_on_an_expired_wait_or_a_conflict_park_should_be_taken() {
        final UUID expired = UUID.randomUUID();
        final UUID conflict = UUID.randomUUID();
        atTheShare(expired, "UNCONFIRMED", "");
        atTheShare(conflict, "UNCONFIRMED", ", failure_code = 'CONFLICT_PENDING'");
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));

        assertThat(transactions.claimForRead(keepAllTargetsShared(expired))).isPresent();
        assertThat(transactions.claimForRead(keepAllTargetsShared(conflict))).isPresent();
    }

    @Test
    void an_applying_transaction_should_carry_its_lock_and_idle_timeouts_and_no_statement_timeout() {
        final UUID hearing = UUID.randomUUID();
        atTheSave(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepSaved(hearing);
        final JdbcOutcomeTransactions transactions = new JdbcOutcomeTransactions(jdbc,
                new TransactionTemplate(transactionManager), new JdbcOutcomeTransactions.Timings(Duration.ofMinutes(1),
                Duration.ofMinutes(1), new TransientLockRetry.Bounds(Duration.ofMillis(1500), Duration.ofSeconds(7))),
                new NoOpOutcomeEventObserver(), Clock.systemUTC(), new OutcomeRollup(jdbc, new NoOpPipelineObserver()),
                new NoOpTerminationPoints());
        final List<String> settings = new ArrayList<>();

        transactions.applyOnce(key, (event, row) -> {
            settings.add(jdbc.sql("SELECT current_setting('lock_timeout') || ' ' "
                    + "|| current_setting('idle_in_transaction_session_timeout') || ' ' "
                    + "|| current_setting('statement_timeout')").query(String.class).single());
            return new Decision.NoChange(OutcomeRules.ROW_MOVED_ON);
        });

        assertThat(settings).containsExactly("1500ms 7s 0");
        assertThat(jdbc.sql("SELECT current_setting('lock_timeout')").query(String.class).single())
                .as("transaction-local").isEqualTo("0");
    }

    @Test
    void a_recording_that_waits_past_its_lock_timeout_should_be_tried_again_and_applied_with_one_read()
            throws Exception {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        holdSlot(hearing);
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final AtomicInteger retries = new AtomicInteger();
        final JdbcOutcomeTransactions transactions = new JdbcOutcomeTransactions(jdbc,
                new TransactionTemplate(transactionManager), new JdbcOutcomeTransactions.Timings(Duration.ofMinutes(1),
                Duration.ofMinutes(1), new TransientLockRetry.Bounds(Duration.ofMillis(300), Duration.ofSeconds(10))),
                new NoOpOutcomeEventObserver(), Clock.systemUTC(), new OutcomeRollup(jdbc, new NoOpPipelineObserver()),
                new NoOpTerminationPoints(), new TransientLockRetry(retry -> {
                    retries.incrementAndGet();
                    Thread.sleep(400);
                }));
        final HearingQueries queries = mock(HearingQueries.class);
        final CountDownLatch locked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService other = Executors.newSingleThreadExecutor()) {
            when(queries.shareResult(any(), any(), any())).thenAnswer(call -> {
                other.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    jdbc.sql("SELECT 1 FROM bulk_resulting_hearing WHERE hearing_id = :h FOR UPDATE")
                            .param("h", hearing).query(Integer.class).single();
                    locked.countDown();
                    try {
                        // Held past the first try's 300 ms lock wait, released before the retry after its pause.
                        release.await(500, TimeUnit.MILLISECONDS);
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }));
                assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
                return new QueryResult.Ok<>(List.of());
            });
            final KeptEventStore store = new JdbcKeptEventStore(jdbc, new TransactionTemplate(transactionManager),
                    Duration.ofMinutes(1), 5);

            new OutcomeEventApplier(transactions, store, new NoOpOutcomeEventObserver(), queries).apply(key);
        } finally {
            release.countDown();
        }

        verify(queries, times(1)).shareResult(any(), any(), any());
        assertThat(retries).as("one retry after the 55P03").hasValue(1);
        assertThat(claim(key)).containsEntry("state", "APPLIED").containsEntry("reason", "CHANGED");
        assertThat(failureCount(key)).isZero();
    }

    @Test
    void a_wait_set_by_an_application_with_no_claim_should_clear_an_expired_claim() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));
        claimed(transactions, key);
        jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now() - interval '1 second' WHERE event_id = :e")
                .param("e", key.eventId()).update();

        assertThat(transactions.applyOnce(key, (event, row) -> new Decision.Wait(OutcomeRules.AWAITING_COMMAND)))
                .isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(claim(key)).containsEntry("state", "RECEIVED").containsEntry("reason", "AWAITING_COMMAND")
                .containsEntry("read_claim_token", null);
    }

    @Test
    void a_recording_judged_on_a_row_since_changed_should_be_lost_and_keep_the_claim() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", PRIOR_SHARER);
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));
        final UUID token = claimed(transactions, key);

        assertThat(transactions.recordWithAnswer(key, token, (event, row) -> new Decision.Settle(row.rowVersion() - 1,
                "SUCCESS", null, null, null, null, new Decision.ReadShare(
                LocalDate.of(2026, 12, 1))))).isEqualTo(OutcomeTransactions.Result.LOST);

        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS");
        assertThat(priorSharerKept(hearing)).as("no sharer or shared time written").isTrue();
        assertThat(claim(key)).containsEntry("state", "RECEIVED").containsEntry("read_claim_token", token);
    }

    @Test
    void a_success_from_a_read_should_record_the_submitter_and_the_start_of_the_shared_day() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        holdSlot(hearing);
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));
        final UUID token = claimed(transactions, key);

        assertThat(transactions.recordWithAnswer(key, token, (event, row) -> new Decision.Settle(row.rowVersion(),
                "SUCCESS", null, null, null, null, new Decision.ReadShare(LocalDate.of(2026, 11, 30)))))
                .isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(jdbc.sql("""
                        SELECT status, shared_by,
                               shared_at = TIMESTAMP '2026-11-30 00:00' AT TIME ZONE 'Europe/London' AS day_start
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""").param("h", hearing).query().singleRow())
                .as("the submitter, from the row's batch")
                .containsEntry("status", "SUCCESS").containsEntry("shared_by", USER).containsEntry("day_start", true);
        assertThat(batch()).containsEntry("status", "COMPLETED").containsEntry("done_count", 1);
    }

    @Test
    void a_failure_settled_should_record_no_sharer() {
        final UUID hearing = UUID.randomUUID();
        claimedAtTheSave(hearing, "IN_PROGRESS", "");
        holdSlot(hearing);
        final KeptEventKey key = keepSaved(hearing);

        assertThat(observed(mock(OutcomeEventObserver.class)).applyOnce(key, (event, row) -> new Decision.Settle(
                row.rowVersion(), "NOT_ELIGIBLE", "SAVE_RESULTS_NOT_PERMITTED", SAVE_DETAIL, "STATE", "201")))
                .isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(sharedFacts(hearing)).containsEntry("shared_by", null).containsEntry("at_receipt", null);
    }

    @Test
    void a_failure_settled_or_a_park_should_leave_a_sharer_and_time_already_held_as_they_were() {
        final UUID settled = UUID.randomUUID();
        final UUID parked = UUID.randomUUID();
        claimedAtTheSave(settled, "IN_PROGRESS", PRIOR_SHARER);
        claimedAtTheSave(parked, "IN_PROGRESS", PRIOR_SHARER);
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));

        assertThat(transactions.applyOnce(keepSaved(settled), (event, row) -> new Decision.Settle(row.rowVersion(),
                "NOT_ELIGIBLE", "SAVE_RESULTS_NOT_PERMITTED", SAVE_DETAIL, "STATE", "201")))
                .isEqualTo(OutcomeTransactions.Result.DONE);
        assertThat(transactions.applyOnce(keepSaved(parked), (event, row) -> new Decision.Park(row.rowVersion(),
                "CONFLICT_PENDING", SAVE_DETAIL))).isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(PipelineRows.read(jdbc, settled)).containsEntry("status", "NOT_ELIGIBLE");
        assertThat(PipelineRows.read(jdbc, parked)).containsEntry("status", "UNCONFIRMED");
        assertThat(priorSharerKept(settled)).as("a rejection settle").isTrue();
        assertThat(priorSharerKept(parked)).as("a park").isTrue();
    }

    @Test
    void a_success_from_a_read_on_a_british_summer_time_day_should_record_its_start_in_london() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));
        final UUID token = claimed(transactions, key);

        assertThat(transactions.recordWithAnswer(key, token, (event, row) -> new Decision.Settle(row.rowVersion(),
                "SUCCESS", null, null, null, null, new Decision.ReadShare(LocalDate.of(2026, 7, 1)))))
                .isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(jdbc.sql("""
                        SELECT shared_by, shared_at = TIMESTAMPTZ '2026-06-30 23:00:00+00' AS london_midnight
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""").param("h", hearing).query().singleRow())
                .containsEntry("shared_by", USER).containsEntry("london_midnight", true);
    }

    @Test
    void shared_elsewhere_should_record_the_sharer_and_the_start_of_the_shared_day_free_the_slot_and_roll_up() {
        final UUID hearing = UUID.randomUUID();
        final UUID sharer = UUID.fromString("99999999-9999-4999-8999-999999999991");
        atTheShare(hearing, "IN_PROGRESS", ", first_unconfirmed_at = TIMESTAMPTZ '" + FIRST_UNCONFIRMED + "'");
        holdSlot(hearing);
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);
        final JdbcOutcomeTransactions transactions = observed(observer);
        final UUID token = claimed(transactions, key);

        assertThat(transactions.recordWithAnswer(key, token, (event, row) -> new Decision.SharedElsewhere(
                row.rowVersion(), sharer, LocalDate.of(2026, 11, 30)))).isEqualTo(OutcomeTransactions.Result.DONE);

        assertThat(jdbc.sql("""
                        SELECT status, failure_code, failure_detail, shared_by, inflight_slot,
                               shared_at = TIMESTAMP '2026-11-30 00:00' AT TIME ZONE 'Europe/London' AS day_start,
                               first_unconfirmed_at = TIMESTAMPTZ '2026-12-01 09:00:00+00' AS first_kept
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""").param("h", hearing).query().singleRow())
                .containsEntry("status", "SHARED_ELSEWHERE").containsEntry("failure_code", null)
                .containsEntry("failure_detail", null).containsEntry("shared_by", sharer)
                .containsEntry("inflight_slot", null).containsEntry("day_start", true)
                .containsEntry("first_kept", true);
        assertThat(batch()).containsEntry("status", "COMPLETED").containsEntry("done_count", 1);
        verify(observer).finalChange(new StatusChange("event", new BulkRef(BULK, BATCH_REF), hearing, "IN_PROGRESS",
                "SHARED_ELSEWHERE", Step.SHARE_SENT, 1, null, null, null), null, null);
        assertThat(claim(key)).containsEntry("state", "APPLIED").containsEntry("reason", "CHANGED");
    }

    @Test
    void a_shared_elsewhere_judged_on_a_row_since_changed_should_be_lost_keep_the_claim_and_write_nothing() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        holdSlot(hearing);
        final Map<String, Object> before = PipelineRows.read(jdbc, hearing);
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);
        final JdbcOutcomeTransactions transactions = observed(observer);
        final UUID token = claimed(transactions, key);

        assertThat(transactions.recordWithAnswer(key, token, (event, row) -> new Decision.SharedElsewhere(
                row.rowVersion() - 1, UUID.fromString("99999999-9999-4999-8999-999999999991"),
                LocalDate.of(2026, 11, 30)))).isEqualTo(OutcomeTransactions.Result.LOST);

        assertThat(PipelineRows.read(jdbc, hearing)).isEqualTo(before);
        assertThat(jdbc.sql("""
                        SELECT shared_by IS NULL AND shared_at IS NULL AS unshared
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""").param("h", hearing)
                .query(Boolean.class).single()).as("no sharer or shared time written").isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id = :h").param("h", hearing)
                .query(Integer.class).single()).as("the slot still held").isOne();
        assertThat(batch()).containsEntry("status", "IN_PROGRESS").containsEntry("done_count", 0);
        assertThat(claim(key)).containsEntry("state", "RECEIVED").containsEntry("read_claim_token", token);
        verifyNoInteractions(observer);
    }

    @Test
    void a_recording_whose_judgement_asks_for_another_read_should_fail_and_write_nothing() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        holdSlot(hearing);
        final Map<String, Object> before = PipelineRows.read(jdbc, hearing);
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final OutcomeEventObserver observer = mock(OutcomeEventObserver.class);
        final JdbcOutcomeTransactions transactions = observed(observer);
        final UUID token = claimed(transactions, key);

        assertThatThrownBy(() -> transactions.recordWithAnswer(key, token,
                (event, row) -> new Decision.NeedsSharedRead(row.rowVersion())))
                .isInstanceOf(IllegalStateException.class);

        assertThat(PipelineRows.read(jdbc, hearing)).isEqualTo(before);
        assertThat(batch()).containsEntry("status", "IN_PROGRESS").containsEntry("done_count", 0);
        assertThat(claim(key)).containsEntry("state", "RECEIVED").containsEntry("reason", "READ_CLAIMED")
                .containsEntry("read_claim_token", token);
        verifyNoInteractions(observer);
    }

    private static List<ILoggingEvent> about(final List<ILoggingEvent> lines, final KeptEventKey key) {
        return lines.stream().filter(line -> key.eventId().toString().equals(line.getMDCPropertyMap().get("eventId")))
                .toList();
    }

    @Test
    void an_error_decision_should_mark_the_event_error_and_log_one_warn_line_with_its_ids() {
        final UUID hearing = UUID.randomUUID();
        atTheSave(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepSaved(hearing);
        final List<ILoggingEvent> lines;

        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            assertThat(observed(mock(OutcomeEventObserver.class)).applyOnce(key,
                    (event, row) -> new Decision.Error("PAYLOAD_MISMATCH"))).isEqualTo(OutcomeTransactions.Result.DONE);
            lines = capture.quietEvents();
        }

        assertThat(claim(key)).containsEntry("state", "ERROR").containsEntry("reason", "PAYLOAD_MISMATCH");
        final List<ILoggingEvent> found = about(lines, key);
        assertThat(found).as("one line about the event").hasSize(1);
        assertThat(found.getFirst().getLevel()).isEqualTo(Level.WARN);
        assertThat(found.getFirst().getFormattedMessage())
                .isEqualTo("Kept event in ERROR: event=" + SAVED + ", reason=PAYLOAD_MISMATCH");
        assertThat(found.getFirst().getMDCPropertyMap()).containsEntry("eventName", SAVED)
                .containsEntry("batchRef", BATCH_REF.toString()).containsEntry("hearingId", hearing.toString())
                .containsEntry("step", "save").containsEntry("attempt", "1")
                .containsEntry("commandRef", BATCH_REF + ":" + hearing + ":" + PipelineRows.DAY + ":1:save")
                .containsEntry("fromStatus", "IN_PROGRESS").containsEntry("toStatus", "IN_PROGRESS")
                .doesNotContainKey("bulkId");
    }

    @Test
    void a_failure_counted_to_the_limit_on_an_id_not_in_bulk_form_should_log_one_warn_line_by_event_only() {
        final UUID eventId = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO bulk_event_inbox (event_id, event_name, correlation_id, bulk_id, hearing_id,
                                                      hearing_day, attempt, step)
                        VALUES (:e, :n, 'not-in-bulk-form', :b, :h, DATE '2026-12-01', 1, 'save')""")
                .param("e", eventId).param("n", SAVED).param("b", BULK).param("h", UUID.randomUUID()).update();
        final KeptEventKey key = new KeptEventKey(eventId, SAVED);
        final JdbcKeptEventStore store = new JdbcKeptEventStore(jdbc, new TransactionTemplate(transactionManager),
                Duration.ofMinutes(1), 1);
        final List<ILoggingEvent> lines;

        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            assertThat(store.countFailure(key, Optional.empty())).isEqualTo("ERROR");
            lines = capture.quietEvents();
        }

        final List<ILoggingEvent> found = about(lines, key);
        assertThat(found).as("one line about the event").hasSize(1);
        assertThat(found.getFirst().getLevel()).isEqualTo(Level.WARN);
        assertThat(found.getFirst().getFormattedMessage())
                .isEqualTo("Kept event in ERROR: event=" + SAVED + ", reason=FAILED_REPEATEDLY");
        assertThat(found.getFirst().getMDCPropertyMap()).containsOnlyKeys("eventId", "eventName")
                .containsEntry("eventName", SAVED);
    }

    /** The one line an application that committed logs about its event. */
    private static ILoggingEvent theLineOf(final KeptEventKey key, final Supplier<OutcomeTransactions.Result> applying) {
        final List<ILoggingEvent> lines;
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            assertThat(applying.get()).isEqualTo(OutcomeTransactions.Result.DONE);
            lines = capture.quietEvents();
        }
        final List<ILoggingEvent> found = about(lines, key);
        assertThat(found).as("one line about the event").hasSize(1);
        return found.getFirst();
    }

    private Object storedStatus(final UUID hearing) {
        return PipelineRows.read(jdbc, hearing).get("status");
    }

    private void assertLine(final ILoggingEvent line, final Level level, final String message, final String from,
                            final String to) {
        assertThat(line.getLevel()).isEqualTo(level);
        assertThat(line.getFormattedMessage()).isEqualTo(message);
        assertThat(line.getMDCPropertyMap()).containsEntry("fromStatus", from).containsEntry("toStatus", to);
    }

    @Test
    void a_save_or_attendance_confirmation_on_an_unconfirmed_row_should_log_the_status_it_wrote() {
        final UUID saving = UUID.randomUUID();
        final UUID attending = UUID.randomUUID();
        PipelineRows.row(jdbc, saving, "UNCONFIRMED", "DRAFT_SENT", "command_correlation_id = '"
                + PipelineRows.saveId(saving) + "', next_attempt_at = NULL");
        PipelineRows.row(jdbc, attending, "UNCONFIRMED", "ATTENDANCE_SENT", "pending_defendant_id = '" + D1
                + "', next_attempt_at = NULL");
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));
        final KeptEventKey saved = keepSaved(saving);
        final KeptEventKey attended = keepSaved(attending);

        final ILoggingEvent saveLine = theLineOf(saved, () -> transactions.applyOnce(saved,
                (event, row) -> new Decision.ConfirmSave(row.rowVersion(), 1)));
        final ILoggingEvent attendanceLine = theLineOf(attended, () -> transactions.applyOnce(attended,
                (event, row) -> new Decision.ConfirmAttendance(D1, row.rowVersion())));

        final String applied = "Kept event applied: event=" + SAVED + ", reason=CHANGED";
        assertLine(saveLine, Level.INFO, applied, "UNCONFIRMED", "IN_PROGRESS");
        assertLine(attendanceLine, Level.INFO, applied, "UNCONFIRMED", "IN_PROGRESS");
        assertThat(storedStatus(saving)).as("the save's toStatus is what was written")
                .isEqualTo(saveLine.getMDCPropertyMap().get("toStatus"));
        assertThat(storedStatus(attending)).as("the attendance's toStatus is what was written")
                .isEqualTo(attendanceLine.getMDCPropertyMap().get("toStatus"));
    }

    @Test
    void a_waiting_event_should_log_one_info_waiting_line_with_the_row_unchanged() {
        final UUID hearing = UUID.randomUUID();
        atTheSave(hearing, "IN_PROGRESS", "");
        final KeptEventKey key = keepSaved(hearing);

        final ILoggingEvent line = theLineOf(key, () -> observed(mock(OutcomeEventObserver.class)).applyOnce(key,
                (event, row) -> new Decision.Wait(OutcomeRules.AWAITING_COMMAND)));

        assertLine(line, Level.INFO, "Kept event waiting: event=" + SAVED + ", reason=" + OutcomeRules.AWAITING_COMMAND,
                "IN_PROGRESS", "IN_PROGRESS");
        assertThat(storedStatus(hearing)).isEqualTo("IN_PROGRESS");
    }

    @Test
    void an_ownership_write_should_log_one_info_applied_line_with_its_reason_and_the_row_unchanged() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "NOT_SHARED", "DRAFT_SENT", "command_correlation_id = '"
                + PipelineRows.saveId(hearing) + "'");
        final KeptEventKey key = keepSaved(hearing);

        final ILoggingEvent line = theLineOf(key, () -> observed(mock(OutcomeEventObserver.class)).applyOnce(key,
                (event, row) -> new Decision.RecordOwnership(OutcomeRules.ROW_FINAL, row.rowVersion(), 5)));

        assertLine(line, Level.INFO, "Kept event applied: event=" + SAVED + ", reason=" + OutcomeRules.ROW_FINAL,
                "NOT_SHARED", "NOT_SHARED");
        assertThat(storedStatus(hearing)).isEqualTo("NOT_SHARED");
    }

    @Test
    void a_late_success_from_unconfirmed_should_log_success_as_stored() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "UNCONFIRMED", ", failure_code = 'CONFLICT_PENDING', first_unconfirmed_at = TIMESTAMPTZ '"
                + FIRST_UNCONFIRMED + "'");
        final KeptEventKey key = keepSuccess(hearing);

        final ILoggingEvent line = theLineOf(key, () -> observed(mock(OutcomeEventObserver.class)).applyOnce(key,
                (event, row) -> new Decision.LateSuccess(row.rowVersion())));

        assertLine(line, Level.INFO, "Kept event applied: event=" + SUCCESS + ", reason=CHANGED", "UNCONFIRMED",
                "SUCCESS");
        assertThat(storedStatus(hearing)).isEqualTo(line.getMDCPropertyMap().get("toStatus"));
    }

    @Test
    void a_shared_elsewhere_settle_should_log_shared_elsewhere_as_stored() {
        final UUID hearing = UUID.randomUUID();
        atTheShare(hearing, "IN_PROGRESS", "");
        holdSlot(hearing);
        final KeptEventKey key = keepAllTargetsShared(hearing);
        final JdbcOutcomeTransactions transactions = observed(mock(OutcomeEventObserver.class));
        final UUID token = claimed(transactions, key);

        final ILoggingEvent line = theLineOf(key, () -> transactions.recordWithAnswer(key, token,
                (event, row) -> new Decision.SharedElsewhere(row.rowVersion(),
                        UUID.fromString("99999999-9999-4999-8999-999999999991"), LocalDate.of(2026, 11, 30))));

        assertLine(line, Level.INFO, "Kept event applied: event=" + MANAGE + ", reason=CHANGED", "IN_PROGRESS",
                "SHARED_ELSEWHERE");
        assertThat(storedStatus(hearing)).isEqualTo(line.getMDCPropertyMap().get("toStatus"));
    }

    private Map<String, Object> batch() {
        return jdbc.sql("SELECT status, done_count, failed_count FROM bulk_resulting WHERE bulk_id = :b")
                .param("b", BULK).query().singleRow();
    }
}

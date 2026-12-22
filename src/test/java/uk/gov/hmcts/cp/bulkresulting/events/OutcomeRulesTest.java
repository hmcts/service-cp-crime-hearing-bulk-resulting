package uk.gov.hmcts.cp.bulkresulting.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.BULK;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D1;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D2;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.DAY;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.HEARING;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.O1;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.O2;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.attendanceId;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.targets;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.targetsWithOffences;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId.CommandStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;

class OutcomeRulesTest {

    private static final OutcomeBatchFacts BATCH = new OutcomeBatchFacts(UUID.randomUUID(), DAY, "IN_PROGRESS", 1,
            null);
    private static final PayloadFields ATTENDANCE_PAYLOAD = new PayloadFields(false, HEARING, D1, DAY, null, null, null,
            null);

    private static CorrelationId att(final int attempt, final UUID defendant) {
        return new CorrelationId(BULK, HEARING, DAY, attempt, CommandStep.ATTENDANCE, defendant);
    }

    private static KeptEvent attendanceEvent(final CorrelationId id) {
        return new KeptEvent(UUID.randomUUID(), OutcomeEventName.DEFENDANT_ATTENDANCE_UPDATED, id, ATTENDANCE_PAYLOAD);
    }

    private static HearingRowState row(final String status, final String code, final Step step, final int attempt,
                                       final UUID pending, final List<UUID> confirmed, final String commandId) {
        return new HearingRowState(status, code, step, attempt, pending, confirmed, commandId, null, targets(), 7,
                List.of(), 0, null, null, null, BATCH);
    }

    private static HearingRowState waitingOnD1() {
        return row("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 1, D1, List.of(), attendanceId(D1));
    }

    @Nested
    @DisplayName("Receipt checks (rules 1 and 2)")
    class Receipt {

        @Test
        void a_missing_required_field_or_a_malformed_one_should_be_malformed() {
            final CorrelationId id = att(1, D1);
            assertThat(OutcomeRules.receiptCheck(OutcomeEventName.DEFENDANT_ATTENDANCE_UPDATED, id,
                    new PayloadFields(false, HEARING, null, null, null, null, null, null)))
                    .contains(OutcomeRules.MALFORMED_PAYLOAD);
            assertThat(OutcomeRules.receiptCheck(OutcomeEventName.DEFENDANT_ATTENDANCE_UPDATED, id,
                    new PayloadFields(true, HEARING, D1, null, null, null, null, null)))
                    .contains(OutcomeRules.MALFORMED_PAYLOAD);
            assertThat(OutcomeRules.receiptCheck(OutcomeEventName.MANAGE_RESULTS_FAILED, id,
                    new PayloadFields(false, HEARING, null, null, "STATE", null, null, null)))
                    .contains(OutcomeRules.MALFORMED_PAYLOAD);
            assertThat(OutcomeRules.receiptCheck(OutcomeEventName.DRAFT_RESULT_SAVED, id,
                    new PayloadFields(false, null, null, null, null, null, null, null)))
                    .contains(OutcomeRules.MALFORMED_PAYLOAD);
        }

        @Test
        void a_payload_that_disagrees_with_the_correlation_id_should_be_a_mismatch() {
            final CorrelationId id = att(1, D1);
            for (final PayloadFields payload : List.of(
                    new PayloadFields(false, UUID.randomUUID(), D1, DAY, null, null, null, null),
                    new PayloadFields(false, HEARING, D2, DAY, null, null, null, null),
                    new PayloadFields(false, HEARING, D1, DAY.plusDays(1), null, null, null, null))) {
                assertThat(OutcomeRules.receiptCheck(OutcomeEventName.DEFENDANT_ATTENDANCE_UPDATED, id, payload))
                        .contains(OutcomeRules.PAYLOAD_MISMATCH);
            }
        }

        @Test
        void a_well_formed_payload_should_pass_and_an_empty_success_needs_nothing() {
            assertThat(OutcomeRules.receiptCheck(OutcomeEventName.DEFENDANT_ATTENDANCE_UPDATED, att(1, D1),
                    ATTENDANCE_PAYLOAD)).isEmpty();
            assertThat(OutcomeRules.receiptCheck(OutcomeEventName.HEARING_RESULTED_SUCCESS,
                    new CorrelationId(BULK, HEARING, DAY, 1, CommandStep.SHARE, null),
                    new PayloadFields(false, null, null, null, null, null, null, null))).isEmpty();
        }
    }

    @Nested
    @DisplayName("Attendance (rules 3 to 12)")
    class AttendanceRules {

        @Test
        void the_awaited_defendants_answer_should_confirm_it() {
            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D1)), waitingOnD1()))
                    .isEqualTo(new Decision.ConfirmAttendance(D1, 7));
        }

        @Test
        void an_expired_wait_unconfirmed_row_should_still_confirm() {
            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D1)),
                    row("UNCONFIRMED", null, Step.ATTENDANCE_SENT, 1, D1, List.of(), attendanceId(D1))))
                    .isEqualTo(new Decision.ConfirmAttendance(D1, 7));
        }

        @Test
        void an_event_that_does_not_answer_the_step_should_be_not_an_answer() {
            final KeptEvent saved = new KeptEvent(UUID.randomUUID(), OutcomeEventName.DRAFT_RESULT_SAVED, att(1, D1),
                    ATTENDANCE_PAYLOAD);

            assertThat(OutcomeRules.judge(saved, waitingOnD1())).isEqualTo(new Decision.NoChange(OutcomeRules.NOT_AN_ANSWER));
        }

        @ParameterizedTest
        @EnumSource(value = Step.class, names = {"DRAFT_SAVED", "ATTENDANCE_SENT", "SHARE_SENT"})
        void an_answer_for_a_defendant_not_read_should_be_not_an_answer(final Step step) {
            final UUID notRead = UUID.randomUUID();
            final HearingRowState read = row("IN_PROGRESS", null, step, 1, step == Step.ATTENDANCE_SENT ? D1 : null,
                    List.of(), step == Step.ATTENDANCE_SENT ? attendanceId(D1) : "x");

            assertThat(OutcomeRules.judge(attendanceEvent(att(1, notRead)), read))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.NOT_AN_ANSWER));
        }

        @Test
        void an_answer_for_any_defendant_before_the_read_should_follow_the_rules_as_before() {
            final HearingRowState notYetRead = new HearingRowState("IN_PROGRESS", null, null, 1, null, List.of(), null,
                    null, null, 7, List.of(), null, null, null, null, BATCH);

            assertThat(OutcomeRules.judge(attendanceEvent(att(1, UUID.randomUUID())), notYetRead))
                    .isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
        }

        @Test
        void an_answer_before_the_command_is_recorded_should_wait() {
            final HearingRowState savedOnly = row("IN_PROGRESS", null, Step.DRAFT_SAVED, 1, null, List.of(), null);

            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D1)), savedOnly))
                    .isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
            assertThat(OutcomeRules.judge(attendanceEvent(att(2, D1)), waitingOnD1()))
                    .isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
        }

        @Test
        void a_try_rolled_back_should_be_command_not_sent() {
            final HearingRowState rolledBack = row("IN_PROGRESS", null, Step.DRAFT_SAVED, 1, null, List.of(),
                    attendanceId(D1));

            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D1)), rolledBack))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.COMMAND_NOT_SENT));
        }

        @Test
        void an_answer_for_a_row_past_the_command_should_be_moved_on() {
            final HearingRowState atD1 = waitingOnD1();
            final CorrelationId earlierAttempt = att(1, D2);
            final HearingRowState laterAttempt = row("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 2, D1, List.of(),
                    "x");
            final HearingRowState shareSent = row("IN_PROGRESS", null, Step.SHARE_SENT, 1, null, List.of(D1, D2), "y");
            final HearingRowState atD2 = row("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 1, D2, List.of(D1),
                    attendanceId(D2));

            assertThat(OutcomeRules.judge(attendanceEvent(earlierAttempt), laterAttempt))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D2)), shareSent))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D2)), atD1))
                    .isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D1)), atD2))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
        }

        @Test
        void a_later_defendants_try_rolled_back_after_a_confirmation_should_be_command_not_sent() {
            final HearingRowState rolledBack = row("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 1, null, List.of(D1),
                    attendanceId(D2));

            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D2)), rolledBack))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.COMMAND_NOT_SENT));
        }

        @Test
        void a_second_answer_for_a_confirmed_defendant_should_change_nothing() {
            final HearingRowState confirmed = row("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 1, null, List.of(D1),
                    attendanceId(D1));

            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D1)), confirmed))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
        }

        @Test
        void a_final_or_parked_row_should_change_nothing_whether_or_not_recorded() {
            final HearingRowState finalRecorded = row("NOT_ELIGIBLE", "NOT_PERMITTED", Step.ATTENDANCE_SENT, 1, D1,
                    List.of(), attendanceId(D1));
            final HearingRowState parkedRecorded = row("UNCONFIRMED", "CONFLICT_PENDING", Step.ATTENDANCE_SENT, 1, D1,
                    List.of(), attendanceId(D1));
            final HearingRowState finalNotRecorded = row("TECHNICAL_FAILURE", "REQUEST_REJECTED", Step.DRAFT_SAVED, 1,
                    null, List.of(), null);
            final HearingRowState parkedNotRecorded = row("UNCONFIRMED", "CONFLICT_PENDING", Step.DRAFT_SAVED, 1,
                    null, List.of(), null);

            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D1)), finalRecorded))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D1)), parkedRecorded))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_PARKED));
            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D1)), finalNotRecorded))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D1)), parkedNotRecorded))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_PARKED));
        }

        @Test
        void a_repeat_answer_should_be_recorded_as_sent() {
            final HearingRowState repeated = new HearingRowState("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 1, D1,
                    List.of(), attendanceId(D1), attendanceId(D1), targets(), 9, List.of(), 0, null, null, null, BATCH);

            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D1)), repeated))
                    .isEqualTo(new Decision.ConfirmAttendance(D1, 9));
        }

        @Test
        void judge_an_answer_not_recorded_with_no_defendant_pending_should_follow_the_last_confirmed_in_the_order_read() {
            final HearingRowState afterD1 = row("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 1, null, List.of(D1),
                    attendanceId(D1));
            final HearingRowState afterD2 = row("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 1, null, List.of(D2),
                    attendanceId(D2));
            final HearingRowState noneConfirmed = row("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 1, null, List.of(),
                    "x");

            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D2)), afterD1))
                    .as("D2 comes after the last confirmed defendant, D1")
                    .isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D1)), afterD2))
                    .as("D1 comes before the last confirmed defendant, D2")
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D2)), noneConfirmed))
                    .as("no defendant pending or confirmed yet")
                    .isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
        }
    }

    @Nested
    @DisplayName("Save (rules 4 to 6 and 9 to 12; FR-013, FR-014, FR-017)")
    class SaveRules {

        private static final int VERSION_READ = 3;
        private static final int VERSION_WRITTEN = 4;

        private static CorrelationId save(final int attempt) {
            return new CorrelationId(BULK, HEARING, DAY, attempt, CommandStep.SAVE, null);
        }

        private static KeptEvent saved(final int attempt) {
            return new KeptEvent(UUID.randomUUID(), OutcomeEventName.DRAFT_RESULT_SAVED, save(attempt),
                    new PayloadFields(false, HEARING, null, null, null, null, null, null));
        }

        private static HearingRowState saveRow(final String status, final String code, final Step step,
                                               final int attempt, final String commandId) {
            return new HearingRowState(status, code, step, attempt, null, List.of(), commandId, null, targets(), 7,
                    List.of(), VERSION_READ, null, null, null, BATCH);
        }

        private static HearingRowState waitingOnSave(final String status) {
            return saveRow(status, null, Step.DRAFT_SENT, 1, save(1).value());
        }

        @Test
        void judge_the_awaited_draft_saved_should_confirm_the_save_at_the_version_after_the_one_read() {
            assertThat(OutcomeRules.judge(saved(1), waitingOnSave("IN_PROGRESS")))
                    .isEqualTo(new Decision.ConfirmSave(7, VERSION_WRITTEN));
        }

        @Test
        void judge_a_draft_saved_on_an_expired_wait_unconfirmed_row_should_still_confirm() {
            assertThat(OutcomeRules.judge(saved(1), waitingOnSave("UNCONFIRMED")))
                    .isEqualTo(new Decision.ConfirmSave(7, VERSION_WRITTEN));
        }

        @Test
        void judge_a_late_draft_saved_on_a_final_row_at_the_save_should_record_ownership_only() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("NOT_SHARED", null, Step.DRAFT_SENT, 1, save(1).value())))
                    .isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_FINAL, 7, VERSION_WRITTEN));
        }

        @Test
        void judge_a_late_draft_saved_on_a_parked_row_should_record_ownership_only() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("UNCONFIRMED", "CONFLICT_PENDING", Step.DRAFT_SENT, 1,
                    save(1).value())))
                    .isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_PARKED, 7, VERSION_WRITTEN));
        }

        @Test
        void judge_a_late_draft_saved_on_a_final_row_past_the_save_should_record_ownership_only() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("TECHNICAL_FAILURE", "REQUEST_REJECTED",
                    Step.ATTENDANCE_SENT, 1, "x")))
                    .isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_FINAL, 7, VERSION_WRITTEN));
        }

        @Test
        void judge_a_draft_saved_on_a_success_row_should_record_no_ownership() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("SUCCESS", null, Step.SHARE_SENT, 1, "x")))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
        }

        @Test
        void judge_a_draft_saved_on_a_shared_elsewhere_row_should_record_no_ownership() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("SHARED_ELSEWHERE", null, Step.DRAFT_SENT, 1,
                    save(1).value())))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
        }

        @Test
        void judge_a_second_draft_saved_at_draft_saved_should_record_ownership_again_and_change_no_row() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("IN_PROGRESS", null, Step.DRAFT_SAVED, 1,
                    save(1).value())))
                    .isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_MOVED_ON, 7, VERSION_WRITTEN));
        }

        @Test
        void judge_a_second_draft_saved_at_attendance_sent_should_record_ownership_again_and_change_no_row() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 1, "x")))
                    .isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_MOVED_ON, 7, VERSION_WRITTEN));
        }

        @Test
        void judge_a_second_draft_saved_at_share_sent_should_record_ownership_again_and_change_no_row() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("IN_PROGRESS", null, Step.SHARE_SENT, 1, "y")))
                    .isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_MOVED_ON, 7, VERSION_WRITTEN));
        }

        @Test
        void a_saves_late_draft_saved_after_the_row_moved_on_should_record_ownership_only() {
            final KeptEvent late = new KeptEvent(UUID.randomUUID(), OutcomeEventName.DRAFT_RESULT_SAVED, save(1),
                    ATTENDANCE_PAYLOAD);

            assertThat(OutcomeRules.judge(late, waitingOnD1()))
                    .isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_MOVED_ON, 7, 1));
        }

        @Test
        void judge_attempt_ones_save_once_the_row_is_in_a_later_attempt_past_the_save_should_record_ownership_only() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("IN_PROGRESS", null, Step.DRAFT_SAVED, 2, null)))
                    .isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_MOVED_ON, 7, VERSION_WRITTEN));
        }

        @Test
        void judge_an_earlier_attempts_save_on_a_row_waiting_on_its_resent_save_should_confirm_at_the_version_read_plus_one() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("IN_PROGRESS", null, Step.DRAFT_SENT, 2, save(2).value())))
                    .isEqualTo(new Decision.ConfirmSave(7, VERSION_WRITTEN));
        }

        @Test
        void judge_an_earlier_attempts_save_on_a_row_about_to_resend_its_save_should_confirm() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("IN_PROGRESS", null, Step.READ, 2, null)))
                    .isEqualTo(new Decision.ConfirmSave(7, VERSION_WRITTEN));
        }

        @Test
        void judge_an_earlier_attempts_save_on_an_expired_wait_at_the_resent_save_should_confirm() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("UNCONFIRMED", null, Step.DRAFT_SENT, 2, save(2).value())))
                    .isEqualTo(new Decision.ConfirmSave(7, VERSION_WRITTEN));
        }

        @Test
        void judge_an_earlier_attempts_save_on_a_row_parked_after_a_version_conflict_on_the_resend_should_confirm() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("UNCONFIRMED", "CONFLICT_PENDING", Step.DRAFT_SENT, 2,
                    save(2).value()))).isEqualTo(new Decision.ConfirmSave(7, VERSION_WRITTEN));
        }

        @Test
        void judge_an_earlier_attempts_save_on_a_row_parked_at_its_share_should_record_ownership_only() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("UNCONFIRMED", "CONFLICT_PENDING", Step.SHARE_SENT, 2,
                    "y"))).isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_PARKED, 7, VERSION_WRITTEN));
            assertThat(OutcomeRules.judge(saved(1), saveRow("UNCONFIRMED", "ALL_TARGETS_SHARED_PENDING",
                    Step.SHARE_SENT, 2, "y")))
                    .isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_PARKED, 7, VERSION_WRITTEN));
        }

        @Test
        void judge_an_earlier_attempts_save_once_a_later_attempt_went_final_should_record_ownership_only() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("NOT_SHARED", null, Step.DRAFT_SENT, 2, save(2).value())))
                    .isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_FINAL, 7, VERSION_WRITTEN));
            assertThat(OutcomeRules.judge(saved(1), saveRow("CONFLICT", null, Step.DRAFT_SENT, 2, save(2).value())))
                    .isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_FINAL, 7, VERSION_WRITTEN));
        }

        @Test
        void judge_an_earlier_attempts_save_on_a_success_or_shared_elsewhere_row_should_change_nothing() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("SUCCESS", null, Step.SHARE_SENT, 2, "y")))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
            assertThat(OutcomeRules.judge(saved(1), saveRow("SHARED_ELSEWHERE", null, Step.DRAFT_SENT, 2,
                    save(2).value()))).isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
        }

        @Test
        void judge_a_draft_saved_or_save_rejection_before_the_first_read_should_wait() {
            final HearingRowState claimedNotRead = new HearingRowState("IN_PROGRESS", null, null, 1, null, List.of(),
                    null, null, null, 7, List.of(), null, null, null, null, BATCH);
            final KeptEvent refused = new KeptEvent(UUID.randomUUID(), OutcomeEventName.MANAGE_RESULTS_FAILED, save(1),
                    new PayloadFields(false, HEARING, null, null, "VERSION", "101", null, null));

            assertThat(OutcomeRules.judge(saved(1), claimedNotRead))
                    .isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
            assertThat(OutcomeRules.judge(refused, claimedNotRead))
                    .isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
        }

        @Test
        void judge_an_early_draft_saved_before_the_row_records_the_save_should_wait() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("IN_PROGRESS", null, Step.READ, 1, null)))
                    .isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
        }

        @Test
        void judge_the_waiting_draft_saved_once_the_row_records_the_save_should_confirm() {
            final KeptEvent early = saved(1);

            assertThat(OutcomeRules.judge(early, saveRow("IN_PROGRESS", null, Step.READ, 1, null)))
                    .isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
            assertThat(OutcomeRules.judge(early, waitingOnSave("IN_PROGRESS")))
                    .isEqualTo(new Decision.ConfirmSave(7, VERSION_WRITTEN));
        }

        @Test
        void judge_a_save_not_recorded_on_a_final_row_should_change_nothing_and_record_no_ownership() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("NOT_ELIGIBLE", "HEARING_LOCKED", Step.READ, 1, null)))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
        }

        @Test
        void judge_a_save_not_recorded_on_a_parked_row_should_change_nothing_and_record_no_ownership() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("UNCONFIRMED", "CONFLICT_PENDING", Step.READ, 1, null)))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_PARKED));
        }

        @Test
        void judge_a_save_try_rolled_back_should_be_command_not_sent() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("IN_PROGRESS", null, Step.READ, 1, save(1).value())))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.COMMAND_NOT_SENT));
        }

        @Test
        void judge_a_save_recorded_on_a_row_with_no_version_read_should_be_a_fault() {
            final HearingRowState noVersion = new HearingRowState("IN_PROGRESS", null, Step.DRAFT_SENT, 1, null,
                    List.of(), save(1).value(), null, targets(), 7, List.of(), null, null, null, null, BATCH);

            assertThatThrownBy(() -> OutcomeRules.judge(saved(1), noVersion)).isInstanceOf(IllegalStateException.class);
        }

        @Test
        void judge_a_later_attempts_save_once_the_row_is_in_a_still_later_attempt_should_be_moved_on() {
            assertThat(OutcomeRules.judge(saved(2), saveRow("IN_PROGRESS", null, Step.DRAFT_SAVED, 3, null)))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
        }

        @Test
        void judge_an_earlier_attempts_save_on_a_conflict_park_not_of_the_resent_save_should_record_ownership_only() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("UNCONFIRMED", "CONFLICT_PENDING", Step.DRAFT_SENT, 2,
                    "x"))).isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_PARKED, 7, VERSION_WRITTEN));
        }

        @Test
        void judge_an_earlier_attempts_save_on_a_row_at_draft_sent_under_another_id_should_record_ownership_only() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("IN_PROGRESS", null, Step.DRAFT_SENT, 2, "x")))
                    .isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_MOVED_ON, 7, VERSION_WRITTEN));
        }

        @Test
        void judge_the_earlier_success_before_the_resends_101_should_confirm_then_leave_the_row_unparked() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("IN_PROGRESS", null, Step.DRAFT_SENT, 2, save(2).value())))
                    .isEqualTo(new Decision.ConfirmSave(7, VERSION_WRITTEN));
            final KeptEvent refused = new KeptEvent(UUID.randomUUID(), OutcomeEventName.MANAGE_RESULTS_FAILED, save(2),
                    new PayloadFields(false, HEARING, null, null, "VERSION", "101", null, null));
            assertThat(OutcomeRules.judge(refused, saveRow("IN_PROGRESS", null, Step.DRAFT_SAVED, 2, save(2).value())))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
        }

        @Test
        void judge_the_earlier_success_after_the_resends_101_should_confirm_the_parked_row() {
            final KeptEvent refused = new KeptEvent(UUID.randomUUID(), OutcomeEventName.MANAGE_RESULTS_FAILED, save(2),
                    new PayloadFields(false, HEARING, null, null, "VERSION", "101", null, null));
            assertThat(OutcomeRules.judge(refused, saveRow("IN_PROGRESS", null, Step.DRAFT_SENT, 2, save(2).value())))
                    .isInstanceOf(Decision.Park.class);
            assertThat(OutcomeRules.judge(saved(1), saveRow("UNCONFIRMED", "CONFLICT_PENDING", Step.DRAFT_SENT, 2,
                    save(2).value()))).isEqualTo(new Decision.ConfirmSave(7, VERSION_WRITTEN));
        }
    }

    @Nested
    @DisplayName("Rejections (rules 4 to 6 and 10 to 12; FR-012, FR-015, FR-017; US3 sc 5, US4 sc 4)")
    class Rejections {

        private static final String SAVE_DETAIL = "step=save;attempt=1;event=manage-results-failed";
        private static final String SHARE_DETAIL = "step=share;attempt=1;event=";

        private static CorrelationId save(final int attempt) {
            return new CorrelationId(BULK, HEARING, DAY, attempt, CommandStep.SAVE, null);
        }

        private static CorrelationId share(final int attempt) {
            return new CorrelationId(BULK, HEARING, DAY, attempt, CommandStep.SHARE, null);
        }

        private static KeptEvent manage(final CorrelationId id, final String type, final String code) {
            return new KeptEvent(UUID.randomUUID(), OutcomeEventName.MANAGE_RESULTS_FAILED, id,
                    new PayloadFields(false, HEARING, null, null, type, code, null, null));
        }

        private static KeptEvent answer(final OutcomeEventName name, final CorrelationId id) {
            return new KeptEvent(UUID.randomUUID(), name, id,
                    new PayloadFields(false, HEARING, null, null, null, null, null, null));
        }

        private static HearingRowState rowAt(final String status, final String code, final Step step, final int attempt,
                                             final String commandId, final List<String> shareIds) {
            return new HearingRowState(status, code, step, attempt, null, List.of(D1, D2), commandId, null, targets(),
                    7, shareIds, 3, null, null, null, BATCH);
        }

        private static HearingRowState waitingOnSave(final String status) {
            return rowAt(status, null, Step.DRAFT_SENT, 1, save(1).value(), List.of());
        }

        private static HearingRowState waitingOnShare(final String status) {
            return rowAt(status, null, Step.SHARE_SENT, 1, share(1).value(), List.of(share(1).value()));
        }

        @Test
        void judge_a_version_conflict_on_the_awaited_save_should_park_it() {
            assertThat(OutcomeRules.judge(manage(save(1), "VERSION", "101"), waitingOnSave("IN_PROGRESS")))
                    .isEqualTo(new Decision.Park(7, "CONFLICT_PENDING", SAVE_DETAIL));
        }

        @Test
        void judge_a_version_conflict_on_the_awaited_share_should_park_it() {
            assertThat(OutcomeRules.judge(manage(share(1), "VERSION", "102"), waitingOnShare("IN_PROGRESS")))
                    .isEqualTo(new Decision.Park(7, "CONFLICT_PENDING", SHARE_DETAIL + "manage-results-failed"));
        }

        @Test
        void judge_a_save_rejection_should_settle_as_the_outcome_table_maps_it() {
            assertThat(OutcomeRules.judge(manage(save(1), "STATE", "201"), waitingOnSave("IN_PROGRESS")))
                    .isEqualTo(new Decision.Settle(7, "NOT_ELIGIBLE", "SAVE_RESULTS_NOT_PERMITTED", SAVE_DETAIL,
                            "STATE", "201"));
        }

        @Test
        void judge_an_unrecognised_share_rejection_should_settle_as_a_technical_failure_keeping_the_pair() {
            assertThat(OutcomeRules.judge(manage(share(1), "STATE", "999"), waitingOnShare("IN_PROGRESS")))
                    .isEqualTo(new Decision.Settle(7, "TECHNICAL_FAILURE", "UNRECOGNISED_HEARING_ERROR",
                            SHARE_DETAIL + "manage-results-failed;type=STATE;code=999", null, null));
        }

        @Test
        void judge_share_results_failed_on_the_awaited_share_should_settle_not_eligible() {
            assertThat(OutcomeRules.judge(answer(OutcomeEventName.SHARE_RESULTS_FAILED, share(1)),
                    waitingOnShare("IN_PROGRESS"))).isEqualTo(new Decision.Settle(7, "NOT_ELIGIBLE",
                    "SHARE_RESULTS_FAILED", SHARE_DETAIL + "share-results-failed", null, null));
        }

        @Test
        void judge_results_validation_failed_on_the_awaited_share_should_settle_validation_failed() {
            assertThat(OutcomeRules.judge(answer(OutcomeEventName.RESULTS_VALIDATION_FAILED, share(1)),
                    waitingOnShare("IN_PROGRESS"))).isEqualTo(new Decision.Settle(7, "VALIDATION_FAILED",
                    "RESULTS_VALIDATION_FAILED", SHARE_DETAIL + "results-validation-failed", null, null));
        }

        @Test
        void judge_a_rejection_on_an_expired_wait_unconfirmed_row_should_park_or_settle_it() {
            assertThat(OutcomeRules.judge(manage(save(1), "VERSION", "101"), waitingOnSave("UNCONFIRMED")))
                    .isEqualTo(new Decision.Park(7, "CONFLICT_PENDING", SAVE_DETAIL));
            assertThat(OutcomeRules.judge(manage(share(1), "STATE", "206"), waitingOnShare("UNCONFIRMED")))
                    .isEqualTo(new Decision.Settle(7, "NOT_ELIGIBLE", "HEARING_LOCKED",
                            SHARE_DETAIL + "manage-results-failed", "STATE", "206"));
        }

        @Test
        void judge_a_save_rejection_on_the_row_the_rules_not_built_pin_used_should_settle() {
            final HearingRowState pinRow = new HearingRowState("IN_PROGRESS", null, Step.DRAFT_SENT, 1, null,
                    List.of(), save(1).value(), null, targets(), 7, List.of(), 3, null, null, null, BATCH);

            assertThat(OutcomeRules.judge(manage(save(1), "STATE", "201"), pinRow))
                    .isEqualTo(new Decision.Settle(7, "NOT_ELIGIBLE", "SAVE_RESULTS_NOT_PERMITTED", SAVE_DETAIL,
                            "STATE", "201"));
        }

        @ParameterizedTest
        @EnumSource(value = OutcomeEventName.class, names = {"MANAGE_RESULTS_FAILED", "SHARE_RESULTS_FAILED",
            "RESULTS_VALIDATION_FAILED"})
        void judge_a_share_rejection_on_the_row_the_rules_not_built_pin_used_should_be_command_not_sent(
                final OutcomeEventName name) {
            final HearingRowState pinRow = new HearingRowState("IN_PROGRESS", null, Step.SHARE_SENT, 1, null,
                    List.of(), share(1).value(), null, targets(), 7, List.of(), 3, null, null, null, BATCH);

            assertThat(OutcomeRules.judge(new KeptEvent(UUID.randomUUID(), name, share(1),
                    new PayloadFields(false, HEARING, null, null, "STATE", "201", null, null)), pinRow))
                    .as("a share id not in share_correlation_ids is not recorded as sent (rule 5)")
                    .isEqualTo(new Decision.NoChange(OutcomeRules.COMMAND_NOT_SENT));
        }

        @Test
        void judge_a_save_rejection_not_recorded_should_follow_rules_4_to_6() {
            final KeptEvent rejection = manage(save(1), "STATE", "201");

            assertThat(OutcomeRules.judge(rejection, rowAt("NOT_ELIGIBLE", "HEARING_LOCKED", Step.READ, 1, null,
                    List.of()))).isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
            assertThat(OutcomeRules.judge(rejection, rowAt("UNCONFIRMED", "CONFLICT_PENDING", Step.READ, 1, null,
                    List.of()))).isEqualTo(new Decision.NoChange(OutcomeRules.ROW_PARKED));
            assertThat(OutcomeRules.judge(rejection, rowAt("IN_PROGRESS", null, Step.READ, 1, save(1).value(),
                    List.of()))).isEqualTo(new Decision.NoChange(OutcomeRules.COMMAND_NOT_SENT));
            assertThat(OutcomeRules.judge(manage(save(2), "STATE", "201"), rowAt("IN_PROGRESS", null, Step.READ, 3,
                    null, List.of()))).isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
            assertThat(OutcomeRules.judge(rejection, rowAt("IN_PROGRESS", null, Step.READ, 1, null, List.of())))
                    .isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
        }

        @Test
        void judge_a_share_rejection_not_recorded_should_follow_rules_4_to_6() {
            final KeptEvent rejection = answer(OutcomeEventName.SHARE_RESULTS_FAILED, share(1));

            assertThat(OutcomeRules.judge(rejection, rowAt("TECHNICAL_FAILURE", "REQUEST_REJECTED", Step.SHARE_SENT,
                    1, share(1).value(), List.of()))).isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
            assertThat(OutcomeRules.judge(rejection, rowAt("UNCONFIRMED", "CONFLICT_PENDING", Step.ATTENDANCE_SENT, 1,
                    "x", List.of()))).isEqualTo(new Decision.NoChange(OutcomeRules.ROW_PARKED));
            assertThat(OutcomeRules.judge(rejection, rowAt("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 1,
                    share(1).value(), List.of()))).isEqualTo(new Decision.NoChange(OutcomeRules.COMMAND_NOT_SENT));
            assertThat(OutcomeRules.judge(rejection, rowAt("IN_PROGRESS", null, Step.READ, 2, null, List.of())))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
            assertThat(OutcomeRules.judge(rejection, rowAt("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 1, "x",
                    List.of()))).isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
        }

        @Test
        void judge_an_answer_not_recorded_on_a_row_at_its_attempts_share_under_another_command_should_be_moved_on() {
            final HearingRowState atShare = rowAt("IN_PROGRESS", null, Step.SHARE_SENT, 1, "y", List.of());
            final HearingRowState atShareD2Unconfirmed = row("IN_PROGRESS", null, Step.SHARE_SENT, 1, null,
                    List.of(D1), "y");

            assertThat(OutcomeRules.judge(answer(OutcomeEventName.SHARE_RESULTS_FAILED, share(1)), atShare))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
            assertThat(OutcomeRules.judge(manage(share(1), "STATE", "201"), atShare))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
            assertThat(OutcomeRules.judge(attendanceEvent(att(1, D2)), atShareD2Unconfirmed))
                    .as("an attendance not recorded as sent, the row at its attempt's share")
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
        }

        @Test
        void judge_a_save_rejection_recorded_on_a_row_past_it_should_be_moved_on() {
            assertThat(OutcomeRules.judge(manage(save(1), "VERSION", "101"), rowAt("IN_PROGRESS", null,
                    Step.DRAFT_SAVED, 1, save(1).value(), List.of())))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
            assertThat(OutcomeRules.judge(manage(save(1), "STATE", "201"), rowAt("IN_PROGRESS", null,
                    Step.DRAFT_SENT, 2, save(2).value(), List.of())))
                    .as("attempt 1's save, the row waiting on attempt 2's")
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
        }

        @Test
        void judge_an_earlier_attempts_share_rejection_on_a_row_waiting_on_a_later_share_should_be_moved_on() {
            assertThat(OutcomeRules.judge(manage(share(1), "VERSION", "102"), rowAt("IN_PROGRESS", null,
                    Step.SHARE_SENT, 2, share(2).value(), List.of(share(1).value(), share(2).value()))))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
        }

        @ParameterizedTest
        @EnumSource(value = OutcomeEventName.class, names = {"MANAGE_RESULTS_FAILED", "SHARE_RESULTS_FAILED",
            "RESULTS_VALIDATION_FAILED"})
        void judge_a_share_rejection_recorded_on_a_final_or_parked_row_should_change_nothing(
                final OutcomeEventName name) {
            final KeptEvent rejection = new KeptEvent(UUID.randomUUID(), name, share(1),
                    new PayloadFields(false, HEARING, null, null, "VERSION", "102", null, null));
            final List<String> sent = List.of(share(1).value());
            final Decision rowFinal = new Decision.NoChange(OutcomeRules.ROW_FINAL);
            final Decision rowParked = new Decision.NoChange(OutcomeRules.ROW_PARKED);

            for (final String status : List.of("NOT_SHARED", "TECHNICAL_FAILURE", "NOT_ELIGIBLE", "VALIDATION_FAILED",
                    "SUCCESS", "SHARED_ELSEWHERE")) {
                assertThat(OutcomeRules.judge(rejection, rowAt(status, null, Step.SHARE_SENT, 1, share(1).value(),
                        sent))).as(status).isEqualTo(rowFinal);
            }
            for (final String park : List.of("CONFLICT_PENDING", "ALL_TARGETS_SHARED_PENDING")) {
                assertThat(OutcomeRules.judge(rejection, rowAt("UNCONFIRMED", park, Step.SHARE_SENT, 1,
                        share(1).value(), sent))).as(park).isEqualTo(rowParked);
            }
        }

        @Test
        void judge_an_earlier_attempts_save_rejection_on_a_row_waiting_on_its_resent_save_should_be_moved_on() {
            assertThat(OutcomeRules.judge(manage(save(1), "VERSION", "101"), rowAt("IN_PROGRESS", null,
                    Step.DRAFT_SENT, 2, save(2).value(), List.of())))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
        }

        @Test
        void judge_a_save_rejection_recorded_on_a_final_or_parked_row_should_change_nothing() {
            final KeptEvent rejection = manage(save(1), "VERSION", "101");

            assertThat(OutcomeRules.judge(rejection, rowAt("NOT_SHARED", null, Step.DRAFT_SENT, 1, save(1).value(),
                    List.of()))).isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
            assertThat(OutcomeRules.judge(rejection, rowAt("UNCONFIRMED", "CONFLICT_PENDING", Step.DRAFT_SENT, 1,
                    save(1).value(), List.of()))).isEqualTo(new Decision.NoChange(OutcomeRules.ROW_PARKED));
        }

        @Test
        void judge_a_draft_saved_then_a_version_conflict_for_one_save_should_change_the_row_once_and_record_ownership() {
            final KeptEvent saved = answer(OutcomeEventName.DRAFT_RESULT_SAVED, save(1));

            assertThat(OutcomeRules.judge(saved, waitingOnSave("IN_PROGRESS")))
                    .isEqualTo(new Decision.ConfirmSave(7, 4));
            assertThat(OutcomeRules.judge(manage(save(1), "VERSION", "101"), rowAt("IN_PROGRESS", null,
                    Step.DRAFT_SAVED, 1, save(1).value(), List.of())))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
        }

        @Test
        void judge_a_version_conflict_then_a_draft_saved_for_one_save_should_change_the_row_once_and_record_ownership() {
            assertThat(OutcomeRules.judge(manage(save(1), "VERSION", "101"), waitingOnSave("IN_PROGRESS")))
                    .isEqualTo(new Decision.Park(7, "CONFLICT_PENDING", SAVE_DETAIL));
            assertThat(OutcomeRules.judge(answer(OutcomeEventName.DRAFT_RESULT_SAVED, save(1)), rowAt("UNCONFIRMED",
                    "CONFLICT_PENDING", Step.DRAFT_SENT, 1, save(1).value(), List.of())))
                    .isEqualTo(new Decision.RecordOwnership(OutcomeRules.ROW_PARKED, 7, 4));
        }
    }

    @Nested
    @DisplayName("Share success (rule 7; FR-016, FR-023; US1 sc 1, 2 and 7)")
    class ShareSuccess {

        /**
         * Every final status but SUCCESS that V3's status check admits, so no failure status is special-cased
         * (CONFLICT included, SC-006's interleaving). NOT_TAKEN is left out: a row not taken sends no share.
         */
        private static final List<String> FAILED = List.of("SHARED_ELSEWHERE", "NOT_ELIGIBLE", "DRAFT_IN_PROGRESS",
                "CONFLICT", "SLOTS_UNAVAILABLE", "TECHNICAL_FAILURE", "NOT_SHARED", "VALIDATION_FAILED");

        private static CorrelationId share(final int attempt) {
            return new CorrelationId(BULK, HEARING, DAY, attempt, CommandStep.SHARE, null);
        }

        private static KeptEvent success(final CorrelationId id) {
            return new KeptEvent(UUID.randomUUID(), OutcomeEventName.HEARING_RESULTED_SUCCESS, id,
                    new PayloadFields(false, null, null, null, null, null, null, null));
        }

        private static HearingRowState rowAt(final String status, final String code, final Step step, final int attempt,
                                             final String commandId, final List<String> shareIds) {
            return new HearingRowState(status, code, step, attempt, null, List.of(D1, D2), commandId, null, targets(),
                    7, shareIds, 3, null, null, null, BATCH);
        }

        private static HearingRowState waitingOnShare(final String status) {
            return rowAt(status, null, Step.SHARE_SENT, 1, share(1).value(), List.of(share(1).value()));
        }

        @Test
        void judge_the_awaited_success_should_settle_the_row_as_success_with_no_failure() {
            assertThat(OutcomeRules.judge(success(share(1)), waitingOnShare("IN_PROGRESS")))
                    .isEqualTo(new Decision.Settle(7, "SUCCESS", null, null, null, null));
        }

        @Test
        void judge_a_success_on_an_expired_wait_unconfirmed_row_should_be_a_late_success() {
            assertThat(OutcomeRules.judge(success(share(1)), waitingOnShare("UNCONFIRMED")))
                    .isEqualTo(new Decision.LateSuccess(7));
        }

        @Test
        void judge_a_success_on_a_parked_row_should_be_a_late_success() {
            final Decision late = new Decision.LateSuccess(7);
            final KeptEvent answer = success(share(1));
            final List<String> sent = List.of(share(1).value());

            for (final String park : List.of("CONFLICT_PENDING", "ALL_TARGETS_SHARED_PENDING")) {
                assertThat(OutcomeRules.judge(answer, rowAt("UNCONFIRMED", park, Step.SHARE_SENT, 1,
                        share(1).value(), sent))).as(park).isEqualTo(late);
            }
        }

        @Test
        void judge_an_earlier_attempts_success_on_a_row_not_shared_or_failed_should_be_a_late_success() {
            final Decision late = new Decision.LateSuccess(7);
            final KeptEvent answer = success(share(1));
            final List<String> sent = List.of(share(1).value());

            for (final String status : FAILED) {
                assertThat(OutcomeRules.judge(answer, rowAt(status, "SYNTHETIC_CODE", Step.ATTENDANCE_SENT, 2, "x",
                        sent))).as(status).isEqualTo(late);
            }
        }

        @Test
        void judge_an_earlier_attempts_success_on_a_row_resumed_in_progress_should_settle_it_as_success() {
            assertThat(OutcomeRules.judge(success(share(1)), rowAt("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 2, "x",
                    List.of(share(1).value())))).isEqualTo(new Decision.Settle(7, "SUCCESS", null, null, null, null));
        }

        @Test
        void judge_a_second_success_on_a_success_row_should_be_already_recorded() {
            assertThat(OutcomeRules.judge(success(share(1)), rowAt("SUCCESS", null, Step.SHARE_SENT, 1,
                    share(1).value(), List.of(share(1).value()))))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ALREADY_RECORDED));
        }

        @Test
        void judge_a_success_on_the_row_the_rules_not_built_pin_used_should_be_command_not_sent() {
            final HearingRowState pinRow = new HearingRowState("IN_PROGRESS", null, Step.SHARE_SENT, 1, null,
                    List.of(), share(1).value(), null, targets(), 7, List.of(), 3, null, null, null, BATCH);

            assertThat(OutcomeRules.judge(new KeptEvent(UUID.randomUUID(), OutcomeEventName.HEARING_RESULTED_SUCCESS,
                    share(1), new PayloadFields(false, HEARING, null, null, "STATE", "201", null, null)), pinRow))
                    .as("a share id not in share_correlation_ids is not recorded as sent (rule 5)")
                    .isEqualTo(new Decision.NoChange(OutcomeRules.COMMAND_NOT_SENT));
        }

        @Test
        void judge_a_success_not_recorded_should_follow_rules_4_to_6() {
            final KeptEvent answer = success(share(1));
            final Decision rowFinal = new Decision.NoChange(OutcomeRules.ROW_FINAL);
            final List<String> none = List.of();

            for (final String status : FAILED) {
                assertThat(OutcomeRules.judge(answer, rowAt(status, null, Step.SHARE_SENT, 1, share(1).value(),
                        none))).as(status).isEqualTo(rowFinal);
            }
            assertThat(OutcomeRules.judge(answer, rowAt("UNCONFIRMED", "CONFLICT_PENDING", Step.ATTENDANCE_SENT, 1,
                    "x", List.of()))).isEqualTo(new Decision.NoChange(OutcomeRules.ROW_PARKED));
            assertThat(OutcomeRules.judge(answer, rowAt("IN_PROGRESS", null, Step.READ, 2, null, List.of())))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
            assertThat(OutcomeRules.judge(answer, rowAt("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 1, "x",
                    List.of()))).isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
        }

        @Test
        void judge_an_early_success_should_wait_then_apply_once_the_row_records_the_share() {
            final KeptEvent early = success(share(1));

            assertThat(OutcomeRules.judge(early, rowAt("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 1, "x", List.of())))
                    .isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
            assertThat(OutcomeRules.judge(early, waitingOnShare("IN_PROGRESS")))
                    .isEqualTo(new Decision.Settle(7, "SUCCESS", null, null, null, null));
        }

        @Test
        void judge_an_early_success_once_the_row_went_final_first_should_change_nothing() {
            assertThat(OutcomeRules.judge(success(share(1)), rowAt("TECHNICAL_FAILURE", "REQUEST_REJECTED",
                    Step.ATTENDANCE_SENT, 1, "x", List.of()))).isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
        }
    }

    @Nested
    @DisplayName("STATE \"207\" (rule 8; FR-015, FR-018; US1 sc 4 to 6, SC-006)")
    class AllTargetsShared {

        private static final String DETAIL = "step=share;attempt=1;event=manage-results-failed";
        private static final String PARK = "ALL_TARGETS_SHARED_PENDING";
        private static final UUID SHARER = UUID.fromString("99999999-9999-4999-8999-999999999991");
        private static final UUID OTHER_SHARER = UUID.fromString("99999999-9999-4999-8999-999999999992");
        private static final Decision.ReadShare READ_SHARE = new Decision.ReadShare(SHARER, DAY);
        /** Two template lines: this batch's line ids are built for indexes 0 and 1. */
        private static final OutcomeBatchFacts TWO_LINES = new OutcomeBatchFacts(UUID.randomUUID(), DAY, "IN_PROGRESS",
                2, null);
        private static final List<String> FINAL = List.of("SUCCESS", "SHARED_ELSEWHERE", "NOT_ELIGIBLE",
                "DRAFT_IN_PROGRESS", "CONFLICT", "SLOTS_UNAVAILABLE", "TECHNICAL_FAILURE", "NOT_SHARED",
                "VALIDATION_FAILED");

        private static CorrelationId share(final int attempt) {
            return new CorrelationId(BULK, HEARING, DAY, attempt, CommandStep.SHARE, null);
        }

        private static KeptEvent manage(final CorrelationId id, final String type, final String code) {
            return new KeptEvent(UUID.randomUUID(), OutcomeEventName.MANAGE_RESULTS_FAILED, id,
                    new PayloadFields(false, HEARING, null, null, type, code, null, null));
        }

        private static KeptEvent allTargetsShared() {
            return manage(share(1), "STATE", "207");
        }

        /** A row that sent attempt 1's share, read with O1 (D1) and O2 (D2). */
        private static HearingRowState rowAt(final String status, final String code, final Step step,
                                             final int attempt, final String commandId) {
            return new HearingRowState(status, code, step, attempt, null, List.of(D1, D2), commandId, null,
                    targetsWithOffences(), 7, List.of(share(1).value()), 3, null, null, null, TWO_LINES);
        }

        private static HearingRowState waitingOnShare() {
            return rowAt("IN_PROGRESS", null, Step.SHARE_SENT, 1, share(1).value());
        }

        private static ShareLine thisBatchs(final UUID offence) {
            return new ShareLine(ResultLineIds.lineId(BULK, HEARING, offence, 1), offence, DAY, SHARER);
        }

        private static ShareLine others(final UUID offence) {
            return new ShareLine(UUID.randomUUID(), offence, DAY, SHARER);
        }

        private static QueryResult<List<ShareLine>> lines(final ShareLine... lines) {
            return new QueryResult.Ok<>(List.of(lines));
        }

        private static Decision withAnswer(final HearingRowState row, final QueryResult<List<ShareLine>> answer) {
            return OutcomeRules.judgeWithSharedRead(allTargetsShared(), row, answer);
        }

        @Test
        void judge_a_207_on_a_final_row_should_change_nothing_and_need_no_read() {
            final Decision rowFinal = new Decision.NoChange(OutcomeRules.ROW_FINAL);

            for (final String status : FINAL) {
                assertThat(OutcomeRules.judge(allTargetsShared(), rowAt(status, null, Step.SHARE_SENT, 1,
                        share(1).value()))).as(status).isEqualTo(rowFinal);
            }
        }

        @Test
        void judge_a_207_on_a_row_parked_all_targets_shared_should_change_nothing_and_need_no_read() {
            assertThat(OutcomeRules.judge(allTargetsShared(), rowAt("UNCONFIRMED", PARK, Step.SHARE_SENT, 1,
                    share(1).value()))).isEqualTo(new Decision.NoChange(OutcomeRules.ROW_PARKED));
        }

        @Test
        void judge_a_207_on_the_awaited_share_should_need_the_read() {
            assertThat(OutcomeRules.judge(allTargetsShared(), waitingOnShare()))
                    .isEqualTo(new Decision.NeedsSharedRead(7));
        }

        @Test
        void judge_a_207_on_a_resumed_row_should_need_the_read() {
            assertThat(OutcomeRules.judge(allTargetsShared(), rowAt("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 2,
                    "x"))).isEqualTo(new Decision.NeedsSharedRead(7));
        }

        @Test
        void judge_a_207_on_a_conflict_pending_park_or_an_expired_wait_should_need_the_read() {
            assertThat(OutcomeRules.judge(allTargetsShared(), rowAt("UNCONFIRMED", "CONFLICT_PENDING",
                    Step.SHARE_SENT, 1, share(1).value()))).isEqualTo(new Decision.NeedsSharedRead(7));
            assertThat(OutcomeRules.judge(allTargetsShared(), rowAt("UNCONFIRMED", null, Step.SHARE_SENT, 1,
                    share(1).value()))).isEqualTo(new Decision.NeedsSharedRead(7));
        }

        @Test
        void judge_a_207_on_the_row_the_rules_not_built_pin_used_should_be_command_not_sent() {
            final HearingRowState pinRow = new HearingRowState("IN_PROGRESS", null, Step.SHARE_SENT, 1, null,
                    List.of(), share(1).value(), null, targets(), 7, List.of(), 3, null, null, null, BATCH);

            assertThat(OutcomeRules.judge(allTargetsShared(), pinRow))
                    .as("a share id not in share_correlation_ids is not recorded as sent (rule 5)")
                    .isEqualTo(new Decision.NoChange(OutcomeRules.COMMAND_NOT_SENT));
        }

        @Test
        void judge_a_207_not_recorded_should_follow_rules_4_to_6() {
            final HearingRowState early = new HearingRowState("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 1, null,
                    List.of(D1, D2), "x", null, targetsWithOffences(), 7, List.of(), 3, null, null, null, TWO_LINES);
            final HearingRowState failed = new HearingRowState("NOT_SHARED", "SYNTHETIC_CODE", Step.ATTENDANCE_SENT, 1,
                    null, List.of(D1, D2), "x", null, targetsWithOffences(), 7, List.of(), 3, null, null, null,
                    TWO_LINES);

            assertThat(OutcomeRules.judge(allTargetsShared(), early))
                    .isEqualTo(new Decision.Wait(OutcomeRules.AWAITING_COMMAND));
            assertThat(OutcomeRules.judge(allTargetsShared(), failed))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
        }

        @Test
        void judge_with_an_answer_on_a_recorded_share_row_with_no_targets_read_should_fail() {
            final HearingRowState noTargets = new HearingRowState("IN_PROGRESS", null, Step.SHARE_SENT, 1, null,
                    List.of(D1, D2), share(1).value(), null, null, 7, List.of(share(1).value()), 3, null, null, null,
                    TWO_LINES);

            assertThatThrownBy(() -> withAnswer(noTargets, lines(thisBatchs(O1), thisBatchs(O2))))
                    .isInstanceOf(IllegalStateException.class);
        }

        @Test
        void judge_with_this_batchs_lines_on_every_offence_should_settle_success() {
            assertThat(withAnswer(waitingOnShare(), lines(thisBatchs(O1), thisBatchs(O2))))
                    .isEqualTo(new Decision.Settle(7, "SUCCESS", null, null, null, null, READ_SHARE));
        }

        @Test
        void judge_with_this_batchs_lines_mixed_with_others_should_settle_success() {
            assertThat(withAnswer(waitingOnShare(), lines(new ShareLine(UUID.randomUUID(), O1, DAY, OTHER_SHARER),
                    thisBatchs(O1), others(O2))))
                    .isEqualTo(new Decision.Settle(7, "SUCCESS", null, null, null, null, READ_SHARE));
        }

        @Test
        void judge_with_this_batchs_line_dated_before_another_sharers_should_settle_success_on_this_batchs_date() {
            final Decision decision = withAnswer(waitingOnShare(), lines(new ShareLine(ResultLineIds.lineId(BULK,
                    HEARING, O1, 1), O1, DAY.minusDays(1), SHARER), new ShareLine(UUID.randomUUID(), O2, DAY,
                    OTHER_SHARER)));

            assertThat(decision).isInstanceOf(Decision.Settle.class);
            assertThat(((Decision.Settle) decision).readShare().sharedOn()).as("this batch's own latest date")
                    .isEqualTo(DAY.minusDays(1));
        }

        @Test
        void judge_with_only_others_lines_on_every_offence_should_be_shared_elsewhere_with_the_sharer_and_day() {
            final ShareLine beyondTheTemplate = new ShareLine(ResultLineIds.lineId(BULK, HEARING, O2, 2), O2, DAY,
                    null);

            assertThat(withAnswer(waitingOnShare(), lines(others(O1), beyondTheTemplate)))
                    .isEqualTo(new Decision.SharedElsewhere(7, SHARER, DAY));
        }

        @Test
        void judge_with_a_day_shared_on_only_some_offences_should_park_all_targets_shared() {
            assertThat(withAnswer(waitingOnShare(), lines(thisBatchs(O1))))
                    .isEqualTo(new Decision.Park(7, PARK, DETAIL));
        }

        @Test
        void judge_with_no_line_shown_shared_should_park_all_targets_shared() {
            final Decision park = new Decision.Park(7, PARK, DETAIL);

            assertThat(withAnswer(waitingOnShare(), lines())).isEqualTo(park);
            assertThat(withAnswer(waitingOnShare(), lines(new ShareLine(UUID.randomUUID(), O1, null, null),
                    new ShareLine(UUID.randomUUID(), O2, null, null)))).isEqualTo(park);
        }

        @ParameterizedTest
        @CsvSource({"401", "403"})
        void judge_with_the_read_refused_should_settle_not_eligible_not_permitted(final int status) {
            assertThat(withAnswer(waitingOnShare(), new QueryResult.Refused<>(status)))
                    .isEqualTo(new Decision.Settle(7, "NOT_ELIGIBLE", "NOT_PERMITTED",
                            DETAIL + ";dependency=hearing;status=" + status, null, null));
        }

        @ParameterizedTest
        @CsvSource({"400", "404", "409", "415", "422"})
        void judge_with_the_read_rejected_should_settle_technical_failure_request_rejected(final int status) {
            assertThat(withAnswer(waitingOnShare(), new QueryResult.Rejected<>(status)))
                    .isEqualTo(new Decision.Settle(7, "TECHNICAL_FAILURE", "REQUEST_REJECTED",
                            DETAIL + ";dependency=hearing;status=" + status, null, null));
        }

        @ParameterizedTest
        @CsvSource({"status=408, status=408", "status=429, status=429", "status=503, status=503",
            "failure=timeout, kind=timeout", "failure=reset, kind=reset",
            "failure=connection-refused, kind=connection-refused"})
        void judge_with_a_failure_that_may_pass_should_park_all_targets_shared(final String cause,
                                                                               final String detail) {
            assertThat(withAnswer(waitingOnShare(), new QueryResult.Unavailable<>(cause)))
                    .isEqualTo(new Decision.Park(7, PARK, DETAIL + ";dependency=hearing;" + detail));
        }

        @Test
        void judge_with_an_unreadable_answer_should_park_all_targets_shared() {
            assertThat(withAnswer(waitingOnShare(), new QueryResult.Unreadable<>()))
                    .isEqualTo(new Decision.Park(7, PARK, DETAIL + ";dependency=hearing;kind=unreadable"));
        }

        @Test
        void judge_with_the_answer_on_a_conflict_pending_park_should_replace_it_or_settle() {
            final HearingRowState conflict = rowAt("UNCONFIRMED", "CONFLICT_PENDING", Step.SHARE_SENT, 1,
                    share(1).value());

            assertThat(withAnswer(conflict, lines())).isEqualTo(new Decision.Park(7, PARK, DETAIL));
            assertThat(withAnswer(conflict, lines(thisBatchs(O1), thisBatchs(O2))))
                    .isEqualTo(new Decision.Settle(7, "SUCCESS", null, null, null, null, READ_SHARE));
        }

        @Test
        void judge_with_the_answer_on_a_resumed_row_should_settle_or_park_it() {
            final HearingRowState resumed = rowAt("IN_PROGRESS", null, Step.ATTENDANCE_SENT, 2, "x");

            assertThat(withAnswer(resumed, lines(others(O1), others(O2))))
                    .isEqualTo(new Decision.SharedElsewhere(7, SHARER, DAY));
            assertThat(withAnswer(resumed, new QueryResult.Unavailable<>("status=500")))
                    .isEqualTo(new Decision.Park(7, PARK, DETAIL + ";dependency=hearing;status=500"));
        }

        @Test
        void judge_with_the_answer_once_the_row_went_final_or_parked_all_targets_shared_should_change_nothing() {
            final QueryResult<List<ShareLine>> shared = lines(thisBatchs(O1), thisBatchs(O2));

            assertThat(withAnswer(rowAt("NOT_SHARED", "SYNTHETIC_CODE", Step.SHARE_SENT, 1, share(1).value()), shared))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
            assertThat(withAnswer(rowAt("UNCONFIRMED", PARK, Step.SHARE_SENT, 1, share(1).value()), shared))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_PARKED));
        }

        @Test
        void judge_207_and_version_102_for_one_share_in_either_order_should_end_the_same() {
            final KeptEvent conflict = manage(share(1), "VERSION", "102");
            final HearingRowState parkedConflict = rowAt("UNCONFIRMED", "CONFLICT_PENDING", Step.SHARE_SENT, 1,
                    share(1).value());
            final HearingRowState success = rowAt("SUCCESS", null, Step.SHARE_SENT, 1, share(1).value());
            final HearingRowState parkedShared = rowAt("UNCONFIRMED", PARK, Step.SHARE_SENT, 1, share(1).value());
            final QueryResult<List<ShareLine>> shared = lines(thisBatchs(O1), thisBatchs(O2));

            assertThat(OutcomeRules.judge(conflict, waitingOnShare())).as("102 first")
                    .isEqualTo(new Decision.Park(7, "CONFLICT_PENDING", DETAIL));
            assertThat(withAnswer(parkedConflict, shared)).as("then 207")
                    .isEqualTo(new Decision.Settle(7, "SUCCESS", null, null, null, null, READ_SHARE));
            assertThat(withAnswer(waitingOnShare(), shared)).as("207 first")
                    .isEqualTo(new Decision.Settle(7, "SUCCESS", null, null, null, null, READ_SHARE));
            assertThat(OutcomeRules.judge(conflict, success)).as("then 102")
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
            assertThat(withAnswer(parkedConflict, lines())).as("102, then a lagging 207")
                    .isEqualTo(new Decision.Park(7, PARK, DETAIL));
            assertThat(OutcomeRules.judge(conflict, parkedShared)).as("a lagging 207, then 102")
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_PARKED));
        }
    }

    @Test
    void event_names_should_round_trip_and_refuse_others() {
        for (final OutcomeEventName name : OutcomeEventName.values()) {
            assertThat(OutcomeEventName.fromWireName(name.wireName())).contains(name);
        }
        assertThat(OutcomeEventName.fromWireName("public.hearing.other")).isEmpty();
    }
}

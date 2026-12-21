package uk.gov.hmcts.cp.bulkresulting.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.BULK;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D1;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D2;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.DAY;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.HEARING;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.attendanceId;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.targets;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId.CommandStep;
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
        void judge_attempt_ones_save_once_the_row_is_in_a_later_attempt_should_change_nothing_and_record_no_ownership() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("IN_PROGRESS", null, Step.DRAFT_SAVED, 2, null)))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
        }

        @Test
        void judge_attempt_ones_save_on_a_row_waiting_on_attempt_twos_save_should_not_confirm_or_record_ownership() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("IN_PROGRESS", null, Step.DRAFT_SENT, 2, save(2).value())))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_MOVED_ON));
        }

        @Test
        void judge_attempt_ones_save_once_a_later_attempt_went_final_should_record_no_ownership() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("NOT_SHARED", null, Step.DRAFT_SENT, 2, save(2).value())))
                    .isEqualTo(new Decision.NoChange(OutcomeRules.ROW_FINAL));
        }

        @Test
        void judge_attempt_ones_save_once_a_later_attempt_was_parked_should_record_no_ownership() {
            assertThat(OutcomeRules.judge(saved(1), saveRow("UNCONFIRMED", "CONFLICT_PENDING", Step.DRAFT_SENT, 2,
                    save(2).value()))).isEqualTo(new Decision.NoChange(OutcomeRules.ROW_PARKED));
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
    }

    @Nested
    @DisplayName("Answers whose rules are not built yet (T009, T011, T013) wait, never applied")
    class RulesNotBuilt {

        private static final PayloadFields REJECTION = new PayloadFields(false, HEARING, null, null, "STATE", "201",
                null, null);

        private static HearingRowState sentRow(final Step step, final String commandId) {
            return new HearingRowState("IN_PROGRESS", null, step, 1, null, List.of(), commandId, null, targets(), 7,
                    List.of(), 3, null, null, null, BATCH);
        }

        @Test
        void judge_a_save_rejection_should_wait_as_rule_not_built() {
            final CorrelationId save = new CorrelationId(BULK, HEARING, DAY, 1, CommandStep.SAVE, null);
            final KeptEvent rejection = new KeptEvent(UUID.randomUUID(), OutcomeEventName.MANAGE_RESULTS_FAILED, save,
                    REJECTION);

            assertThat(OutcomeRules.judge(rejection, sentRow(Step.DRAFT_SENT, save.value())))
                    .isEqualTo(new Decision.Wait(OutcomeRules.RULE_NOT_BUILT));
        }

        @ParameterizedTest
        @EnumSource(value = OutcomeEventName.class, names = {"HEARING_RESULTED_SUCCESS", "MANAGE_RESULTS_FAILED",
            "SHARE_RESULTS_FAILED", "RESULTS_VALIDATION_FAILED"})
        void judge_a_share_answer_should_wait_as_rule_not_built(final OutcomeEventName name) {
            final CorrelationId share = new CorrelationId(BULK, HEARING, DAY, 1, CommandStep.SHARE, null);
            final KeptEvent answer = new KeptEvent(UUID.randomUUID(), name, share, REJECTION);

            assertThat(OutcomeRules.judge(answer, sentRow(Step.SHARE_SENT, share.value())))
                    .isEqualTo(new Decision.Wait(OutcomeRules.RULE_NOT_BUILT));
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

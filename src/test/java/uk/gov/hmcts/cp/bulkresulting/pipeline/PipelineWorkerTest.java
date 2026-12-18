package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D1;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D2;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.DAY;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.HEARING;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.STEP_AGE;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.SUBMITTER;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.attendanceId;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.row;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.InactiveOutcomeSource;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.UnreachableUnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.WaitAgainExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitDecision;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingCommands;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.StatusChange;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;

@ExtendWith(MockitoExtension.class)
class PipelineWorkerTest {

    private static final Duration WAIT = Duration.ofSeconds(60);
    private static final Duration WINDOW = Duration.ofSeconds(5);
    private static final Duration CALL_TIME = Duration.ofSeconds(17);
    private static final Duration RESERVE = Duration.ofSeconds(5);
    /** A whole call, then the write reserve, must fit before the deadline: the request may run to D less the reserve. */
    private static final Duration TIME_LEFT_NEEDED = CALL_TIME.plus(RESERVE);
    private static final Backoff BACKOFF = new Backoff(List.of(Duration.ofSeconds(5), Duration.ofSeconds(10)),
            Duration.ofMinutes(2), Duration.ofMinutes(15));

    @Mock
    private HearingRows rows;
    @Mock
    private HearingCommands commands;
    @Mock
    private ExpiredWaitRule rule;
    @Mock
    private UnconfirmedMove move;
    @Mock
    private ReadStep readStep;
    @Mock
    private PipelineObserver observer;

    private PipelineWorker worker;

    @BeforeEach
    void setUp() {
        worker = new PipelineWorker(rows, commands, readStep, new PermissionSweep(rows), rule, move,
                new PipelineWorker.Settings(WAIT, WINDOW, CALL_TIME, RESERVE, BACKOFF), observer);
    }

    private void sendable(final PipelineRow row, final String id, final java.util.UUID defendant) {
        when(rows.recordAttendanceSent(row, id, defendant, WAIT)).thenReturn(Optional.of(4));
        when(rows.mayStillSend(eq(row), eq(4), anyBoolean(), eq(TIME_LEFT_NEEDED))).thenReturn(true);
    }

    @Nested
    @DisplayName("Attendance, one defendant at a time (User Story 2)")
    class Attendance {

        @Test
        void run_after_the_save_should_record_then_send_the_first_defendant_as_the_submitter() {
            final PipelineRow row = row(Step.DRAFT_SAVED, null, List.of(), null, 0, false);
            sendable(row, attendanceId(D1), D1);
            when(commands.attendance(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(row, 4)).thenReturn(true);

            worker.run(row);

            final ArgumentCaptor<AttendanceCommand> sent = ArgumentCaptor.forClass(AttendanceCommand.class);
            verify(commands).attendance(sent.capture(), any());
            assertThat(sent.getValue()).isEqualTo(new AttendanceCommand(SUBMITTER, attendanceId(D1), HEARING, D1, DAY,
                    AttendanceType.NOT_PRESENT));
            verify(rows).mayStillSend(row, 4, false, TIME_LEFT_NEEDED);
            verify(rows).release(row, 4);
        }

        @Test
        void the_send_window_should_start_before_the_command_is_recorded_as_sent() {
            final PipelineRow row = row(Step.DRAFT_SAVED, null, List.of(), null, 0, false);
            final long[] recordedAt = new long[1];
            when(rows.recordAttendanceSent(row, attendanceId(D1), D1, WAIT)).thenAnswer(invocation -> {
                recordedAt[0] = System.nanoTime();
                return Optional.of(4);
            });
            when(rows.mayStillSend(row, 4, false, TIME_LEFT_NEEDED)).thenReturn(true);
            when(commands.attendance(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(row, 4)).thenReturn(true);

            worker.run(row);

            final ArgumentCaptor<SendWindow> window = ArgumentCaptor.forClass(SendWindow.class);
            verify(commands).attendance(any(), window.capture());
            assertThat(window.getValue().length()).isEqualTo(WINDOW);
            assertThat(window.getValue().preparedNanos()).isLessThanOrEqualTo(recordedAt[0]);
        }

        @Test
        void the_pre_send_check_should_ask_for_a_whole_call_and_the_answer_be_needed_by_the_deadline_less_the_reserve() {
            final PipelineRow row = row(Step.DRAFT_SAVED, null, List.of(), null, 0, false);
            sendable(row, attendanceId(D1), D1);
            when(commands.attendance(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(row, 4)).thenReturn(true);

            worker.run(row);

            verify(rows).mayStillSend(row, 4, false, TIME_LEFT_NEEDED);
            final ArgumentCaptor<SendWindow> window = ArgumentCaptor.forClass(SendWindow.class);
            verify(commands).attendance(any(), window.capture());
            assertThat(window.getValue().answerByNanos()).as("plan.md: time left = the deadline less the write reserve")
                    .isEqualTo(PipelineFixtures.DEADLINE_NANOS - RESERVE.toNanos());
        }

        @Test
        void run_after_the_first_confirmation_should_send_the_second_defendant() {
            final PipelineRow row = row(Step.ATTENDANCE_SENT, null, List.of(D1), attendanceId(D1), 0, false);
            sendable(row, attendanceId(D2), D2);
            when(commands.attendance(any(), any())).thenReturn(new CallResult.Uncertain("status=503"));
            when(rows.release(row, 4)).thenReturn(true);

            worker.run(row);

            verify(commands).attendance(eq(new AttendanceCommand(SUBMITTER, attendanceId(D2), HEARING, D2, DAY,
                    AttendanceType.NOT_PRESENT)), any());
            verify(rows).release(row, 4);
        }

        @Test
        void run_with_every_defendant_confirmed_should_send_nothing_and_wait_for_the_share() {
            final PipelineRow row = row(Step.ATTENDANCE_SENT, null, List.of(D1, D2), attendanceId(D2), 0, false);

            worker.run(row);

            verifyNoInteractions(commands);
            verify(rows).waitAgain(row, WAIT);
        }

        @Test
        void run_before_the_save_is_confirmed_should_send_nothing() {
            final PipelineRow row = row(Step.DRAFT_SENT, null, List.of(), null, 0, false);

            worker.run(row);

            verifyNoInteractions(commands);
            verify(rows).waitAgain(row, WAIT);
        }

        @Test
        void a_lost_record_should_send_nothing() {
            final PipelineRow row = row(Step.DRAFT_SAVED, null, List.of(), null, 0, false);
            when(rows.recordAttendanceSent(row, attendanceId(D1), D1, WAIT)).thenReturn(Optional.empty());

            worker.run(row);

            verifyNoInteractions(commands);
            verify(rows, never()).mayStillSend(any(), anyInt(), anyBoolean(), any());
        }

        @Test
        void a_failed_pre_send_check_should_roll_back_without_sending() {
            final PipelineRow row = row(Step.DRAFT_SAVED, null, List.of(), null, 0, false);
            when(rows.recordAttendanceSent(row, attendanceId(D1), D1, WAIT)).thenReturn(Optional.of(4));
            when(rows.mayStillSend(row, 4, false, TIME_LEFT_NEEDED)).thenReturn(false);

            worker.run(row);

            verifyNoInteractions(commands);
            verify(rows).rollBackNotSent(row, 4, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=att;failure=pre-send-check");
        }
    }

    @Nested
    @DisplayName("Call results (FR-034)")
    class CallResults {

        private final PipelineRow row = row(Step.DRAFT_SAVED, null, List.of(), null, 0, false);

        @BeforeEach
        void sendableRow() {
            sendable(row, attendanceId(D1), D1);
        }

        @Test
        void refused_should_be_not_eligible_not_permitted() {
            when(commands.attendance(any(), any())).thenReturn(new CallResult.Refused(403));
            when(rows.finish(row, 4, FinalOutcome.NOT_PERMITTED, "step=att;dependency=hearing;status=403")).thenReturn(true);

            worker.run(row);

            verify(rows).finish(row, 4, FinalOutcome.NOT_PERMITTED, "step=att;dependency=hearing;status=403");
        }

        @Test
        void rejected_should_be_technical_failure_request_rejected() {
            when(commands.attendance(any(), any())).thenReturn(new CallResult.Rejected(400));
            when(rows.finish(row, 4, FinalOutcome.REQUEST_REJECTED, "step=att;dependency=hearing;status=400"))
                    .thenReturn(false);

            worker.run(row);

            verify(rows).finish(row, 4, FinalOutcome.REQUEST_REJECTED, "step=att;dependency=hearing;status=400");
        }

        @Test
        void not_sent_should_roll_back_and_back_off() {
            when(commands.attendance(any(), any())).thenReturn(new CallResult.NotSent("failure=connection-refused"));

            worker.run(row);

            verify(rows).rollBackNotSent(row, 4, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=att;dependency=hearing;failure=connection-refused");
        }

        @Test
        void a_lost_release_should_change_nothing_more() {
            when(commands.attendance(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(row, 4)).thenReturn(false);

            worker.run(row);

            verify(rows).release(row, 4);
            verify(rows, never()).finish(any(), anyInt(), any(), any());
        }
    }

    @Nested
    @DisplayName("Retries and the budget (FR-035)")
    class Retries {

        @Test
        void a_retry_of_the_same_id_should_be_sent_as_a_retry() {
            final PipelineRow row = row(Step.DRAFT_SAVED, null, List.of(), attendanceId(D1), 2, false);
            sendable(row, attendanceId(D1), D1);
            when(commands.attendance(any(), any())).thenReturn(new CallResult.NotSent("failure=timeout"));

            worker.run(row);

            verify(rows).mayStillSend(row, 4, true, TIME_LEFT_NEEDED);
            verify(rows).rollBackNotSent(row, 4, Duration.ofMinutes(2), Duration.ofMinutes(15),
                    "step=att;dependency=hearing;failure=timeout");
        }

        @Test
        void a_retry_with_the_budget_spent_should_fail_with_no_call() {
            final PipelineRow row = row(Step.DRAFT_SAVED, null, List.of(), attendanceId(D1), 1, true);
            when(rows.finish(row, 3, FinalOutcome.DEPENDENCY_UNAVAILABLE, null)).thenReturn(true);

            worker.run(row);

            verifyNoInteractions(commands);
            verify(rows).finish(row, 3, FinalOutcome.DEPENDENCY_UNAVAILABLE, null);
        }

        @Test
        void a_new_id_with_a_spent_budget_should_still_be_sent() {
            final PipelineRow row = row(Step.ATTENDANCE_SENT, null, List.of(D1), attendanceId(D1), 1, true);
            sendable(row, attendanceId(D2), D2);
            when(commands.attendance(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(row, 4)).thenReturn(true);

            worker.run(row);

            verify(rows).mayStillSend(row, 4, false, TIME_LEFT_NEEDED);
        }
    }

    @Nested
    @DisplayName("Expired wait (FR-033)")
    class ExpiredWait {

        private final PipelineRow row = row(Step.ATTENDANCE_SENT, D1, List.of(), attendanceId(D1), 0, false);

        @Test
        void wait_should_be_due_one_event_wait_later_with_no_call() {
            when(rule.decide(Step.ATTENDANCE_SENT, attendanceId(D1), null)).thenReturn(ExpiredWaitDecision.WAIT);

            worker.run(row);

            verify(rows).waitAgain(row, WAIT);
            verifyNoInteractions(commands, move);
        }

        @Test
        void unconfirm_should_use_the_move_under_the_claim() {
            when(rule.decide(Step.ATTENDANCE_SENT, attendanceId(D1), null)).thenReturn(ExpiredWaitDecision.UNCONFIRM);
            when(move.moveToUnconfirmed(row.ref(), 3, PipelineFixtures.TOKEN)).thenReturn(false);

            worker.run(row);

            verify(move).moveToUnconfirmed(row.ref(), 3, PipelineFixtures.TOKEN);
            verifyNoInteractions(commands);
        }

        @Test
        void repeat_should_record_the_marker_then_resend_the_same_id_and_value() {
            when(rule.decide(Step.ATTENDANCE_SENT, attendanceId(D1), null)).thenReturn(ExpiredWaitDecision.REPEAT);
            when(rows.recordRepeatSent(row, WAIT)).thenReturn(Optional.of(4));
            when(rows.mayStillSend(row, 4, true, TIME_LEFT_NEEDED)).thenReturn(true);
            when(commands.attendance(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(row, 4)).thenReturn(true);

            worker.run(row);

            verify(commands).attendance(eq(new AttendanceCommand(SUBMITTER, attendanceId(D1), HEARING, D1, DAY,
                    AttendanceType.NOT_PRESENT)), any());
        }

        @Test
        void a_repeats_send_window_should_start_before_the_repeat_is_recorded() {
            final long[] recordedAt = new long[1];
            when(rule.decide(Step.ATTENDANCE_SENT, attendanceId(D1), null)).thenReturn(ExpiredWaitDecision.REPEAT);
            when(rows.recordRepeatSent(row, WAIT)).thenAnswer(invocation -> {
                recordedAt[0] = System.nanoTime();
                return Optional.of(4);
            });
            when(rows.mayStillSend(row, 4, true, TIME_LEFT_NEEDED)).thenReturn(true);
            when(commands.attendance(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(row, 4)).thenReturn(true);

            worker.run(row);

            final ArgumentCaptor<SendWindow> window = ArgumentCaptor.forClass(SendWindow.class);
            verify(commands).attendance(any(), window.capture());
            assertThat(window.getValue().length()).isEqualTo(WINDOW);
            assertThat(window.getValue().preparedNanos()).isLessThanOrEqualTo(recordedAt[0]);
        }

        @Test
        void repeat_with_the_budget_spent_or_lost_should_send_nothing() {
            final PipelineRow spent = row(Step.ATTENDANCE_SENT, D1, List.of(), attendanceId(D1), 0, true);
            when(rule.decide(any(), any(), any())).thenReturn(ExpiredWaitDecision.REPEAT);
            when(rows.finish(spent, 3, FinalOutcome.DEPENDENCY_UNAVAILABLE, null)).thenReturn(true);
            when(rows.recordRepeatSent(row, WAIT)).thenReturn(Optional.empty());

            worker.run(spent);
            worker.run(row);

            verifyNoInteractions(commands);
        }
    }

    @Nested
    @DisplayName("The read step (User Story 3): decisions recorded, nothing sent")
    class ReadRuns {

        private final PipelineRow unread = row(null, null, List.of(), null, 0, false);

        @Test
        void a_recorded_read_should_record_read_with_the_version_and_ids() {
            when(readStep.read(unread)).thenReturn(new ReadDecision.Recorded(2, PipelineFixtures.targets()));
            when(rows.recordRead(unread, 2, PipelineFixtures.targets())).thenReturn(true);

            worker.run(unread);

            verify(rows).recordRead(unread, 2, PipelineFixtures.targets());
            verifyNoInteractions(commands);
        }

        @Test
        void a_settled_read_should_finish_with_its_code_and_detail() {
            when(readStep.read(unread)).thenReturn(new ReadDecision.Settled(FinalOutcome.WRONG_COURT, "step=read"));
            when(rows.finish(unread, 3, FinalOutcome.WRONG_COURT, "step=read")).thenReturn(true);

            worker.run(unread);

            verify(rows).finish(unread, 3, FinalOutcome.WRONG_COURT, "step=read");
            verifyNoInteractions(commands);
        }

        @Test
        void a_day_shared_elsewhere_should_finish_with_the_sharer_and_date() {
            final java.util.UUID clerk = java.util.UUID.randomUUID();
            when(readStep.read(unread)).thenReturn(new ReadDecision.SharedElsewhere(clerk, DAY));
            when(rows.finishShared(unread, 3, clerk, DAY)).thenReturn(true);

            worker.run(unread);

            verify(rows).finishShared(unread, 3, clerk, DAY);
            verifyNoInteractions(commands);
        }

        @Test
        void a_read_that_may_pass_later_should_back_off_by_the_tries_so_far() {
            final PipelineRow tried = row(null, null, List.of(), null, 1, false);
            when(readStep.read(tried)).thenReturn(
                    new ReadDecision.BackOff("step=read;dependency=hearing;status=503", true));
            when(rows.backOff(tried, Duration.ofSeconds(10), Duration.ofMinutes(15),
                    "step=read;dependency=hearing;status=503", true)).thenReturn(true);

            worker.run(tried);

            verify(rows).backOff(tried, Duration.ofSeconds(10), Duration.ofMinutes(15),
                    "step=read;dependency=hearing;status=503", true);
            verifyNoInteractions(commands);
        }

        @Test
        void a_recheck_that_may_pass_later_should_back_off_without_recording_a_pass() {
            when(readStep.read(unread)).thenReturn(
                    new ReadDecision.BackOff("step=read;dependency=usersgroups;status=503", false));
            when(rows.backOff(unread, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=read;dependency=usersgroups;status=503", false)).thenReturn(true);

            worker.run(unread);

            verify(rows).backOff(unread, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=read;dependency=usersgroups;status=503", false);
            verifyNoInteractions(commands);
        }

        @Test
        void a_permission_withdrawn_should_sweep_the_batch_through_the_store() {
            final String detail = "step=read;dependency=usersgroups;failure=permission-withdrawn";
            when(readStep.read(unread)).thenReturn(new ReadDecision.PermissionWithdrawn(detail));
            when(rows.withdrawPermission(unread, detail)).thenReturn(3);

            worker.run(unread);

            verify(rows).withdrawPermission(unread, detail);
            verify(rows, never()).finish(any(), anyInt(), any(), any());
            verifyNoInteractions(commands);
        }

        @Test
        void a_sweep_whose_initiating_row_moved_on_should_change_nothing_more() {
            final String detail = "step=read;dependency=usersgroups;failure=permission-withdrawn";
            when(readStep.read(unread)).thenReturn(new ReadDecision.PermissionWithdrawn(detail));
            when(rows.withdrawPermission(unread, detail)).thenReturn(0);

            worker.run(unread);

            verify(rows).withdrawPermission(unread, detail);
            verify(rows, never()).finish(any(), anyInt(), any(), any());
            verify(rows, never()).waitAgain(any(), any());
            verifyNoInteractions(commands);
        }

        @Test
        void a_retry_with_the_budget_spent_should_fail_with_no_read() {
            final PipelineRow spent = row(null, null, List.of(), null, 3, true);
            when(rows.finish(spent, 3, FinalOutcome.DEPENDENCY_UNAVAILABLE, null)).thenReturn(true);

            worker.run(spent);

            verify(rows).finish(spent, 3, FinalOutcome.DEPENDENCY_UNAVAILABLE, null);
            verifyNoInteractions(readStep, commands);
        }

        @Test
        void a_lost_write_should_change_nothing_more() {
            when(readStep.read(unread)).thenReturn(new ReadDecision.Recorded(0, PipelineFixtures.targets()));
            when(rows.recordRead(unread, 0, PipelineFixtures.targets())).thenReturn(false);

            worker.run(unread);

            verify(rows).recordRead(unread, 0, PipelineFixtures.targets());
            verify(rows, never()).waitAgain(any(), any());
            verify(rows, never()).release(any(), anyInt());
            verifyNoInteractions(commands);
        }
    }

    @Test
    void the_defaults_should_wait_never_move_and_never_be_active() {
        assertThat(new WaitAgainExpiredWaitRule().decide(Step.ATTENDANCE_SENT, "id", null))
                .isEqualTo(ExpiredWaitDecision.WAIT);
        assertThat(new InactiveOutcomeSource().active()).isFalse();
        assertThatThrownBy(() -> new UnreachableUnconfirmedMove().moveToUnconfirmed(row(Step.ATTENDANCE_SENT, D1,
                List.of(), null, 0, false).ref(), 1, PipelineFixtures.TOKEN)).isInstanceOf(IllegalStateException.class);
    }

    @Nested
    @DisplayName("The pipeline's hook (007 seam; plan.md, Seams with 007)")
    class Hooks {

        private final PipelineRow awaiting = row(Step.ATTENDANCE_SENT, D1, List.of(), attendanceId(D1), 0, false);

        @Test
        void each_run_should_end_by_reporting_its_step_and_duration() {
            final PipelineRow unread = row(null, null, List.of(), null, 0, false);
            when(readStep.read(unread)).thenReturn(new ReadDecision.Recorded(0, PipelineFixtures.targets()));
            when(rows.recordRead(unread, 0, PipelineFixtures.targets())).thenReturn(true);
            final PipelineRow attending = row(Step.DRAFT_SAVED, null, List.of(), null, 0, false);
            sendable(attending, attendanceId(D1), D1);
            when(commands.attendance(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(attending, 4)).thenReturn(true);
            final PipelineRow sharing = row(Step.ATTENDANCE_SENT, null, List.of(D1, D2), attendanceId(D2), 0, false);
            when(rows.waitAgain(sharing, WAIT)).thenReturn(true);

            worker.run(unread);
            worker.run(attending);
            worker.run(sharing);

            verify(observer).stepRunEnded(eq("read"), any(Duration.class));
            verify(observer).stepRunEnded(eq("att"), any(Duration.class));
            verify(observer).stepRunEnded(eq("share"), any(Duration.class));
        }

        @Test
        void a_run_that_throws_should_still_report_its_step() {
            final PipelineRow first = row(Step.DRAFT_SAVED, null, List.of(), null, 0, false);
            final IllegalStateException storeFault = new IllegalStateException("store fault");
            when(rows.recordAttendanceSent(first, attendanceId(D1), D1, WAIT)).thenThrow(storeFault);

            assertThatThrownBy(() -> worker.run(first)).isSameAs(storeFault);

            verify(observer).stepRunEnded(eq("att"), any(Duration.class));
        }

        @Test
        void an_uncertain_send_should_be_reported_and_an_accepted_one_not() {
            final PipelineRow first = row(Step.DRAFT_SAVED, null, List.of(), null, 0, false);
            sendable(first, attendanceId(D1), D1);
            when(commands.attendance(any(), any())).thenReturn(new CallResult.Uncertain("status=503"),
                    new CallResult.Accepted());
            when(rows.release(first, 4)).thenReturn(true);

            worker.run(first);
            verify(observer).commandUncertain("att");
            worker.run(first);

            verify(observer).commandUncertain("att");
        }

        @Test
        void a_lost_write_should_be_reported() {
            final PipelineRow first = row(Step.DRAFT_SAVED, null, List.of(), null, 0, false);
            when(rows.recordAttendanceSent(first, attendanceId(D1), D1, WAIT)).thenReturn(Optional.empty());

            worker.run(first);

            verify(observer).writeLost();
        }

        @Test
        void a_lost_shared_elsewhere_move_should_be_reported() {
            final PipelineRow unread = row(null, null, List.of(), null, 0, false);
            final java.util.UUID clerk = java.util.UUID.randomUUID();
            when(readStep.read(unread)).thenReturn(new ReadDecision.SharedElsewhere(clerk, DAY));
            when(rows.finishShared(unread, 3, clerk, DAY)).thenReturn(false);

            worker.run(unread);

            verify(observer).writeLost();
        }

        @Test
        void a_lost_back_off_should_be_reported() {
            final PipelineRow unread = row(null, null, List.of(), null, 0, false);
            when(readStep.read(unread)).thenReturn(
                    new ReadDecision.BackOff("step=read;dependency=hearing;status=503", true));
            when(rows.backOff(unread, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=read;dependency=hearing;status=503", true)).thenReturn(false);

            worker.run(unread);

            verify(observer).writeLost();
        }

        @Test
        void a_repeat_should_be_reported_once_its_b_has_committed_and_the_wait_as_ended_by_the_deadline() {
            when(rule.decide(Step.ATTENDANCE_SENT, attendanceId(D1), null)).thenReturn(ExpiredWaitDecision.REPEAT);
            when(rows.recordRepeatSent(awaiting, WAIT)).thenReturn(Optional.of(4)).thenReturn(Optional.empty());
            when(rows.mayStillSend(awaiting, 4, true, TIME_LEFT_NEEDED)).thenReturn(true);
            when(commands.attendance(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(awaiting, 4)).thenReturn(true);

            worker.run(awaiting);
            verify(observer).attendanceRepeated();
            worker.run(awaiting);

            verify(observer).attendanceRepeated();
            verify(observer).writeLost();
            verify(observer, times(2)).waitEndedByDeadline("att", STEP_AGE);
        }

        @Test
        void a_committed_move_to_unconfirmed_should_be_reported_and_a_lost_one_not() {
            when(rule.decide(Step.ATTENDANCE_SENT, attendanceId(D1), null)).thenReturn(ExpiredWaitDecision.UNCONFIRM);
            when(move.moveToUnconfirmed(awaiting.ref(), 3, PipelineFixtures.TOKEN)).thenReturn(true, false);

            worker.run(awaiting);
            verify(observer).movedToUnconfirmed(new StatusChange(StatusChange.WORKER,
                    new BulkRef(PipelineFixtures.BULK, PipelineFixtures.BULK), HEARING, "IN_PROGRESS", "UNCONFIRMED",
                    Step.ATTENDANCE_SENT, 1, null, null, null));
            worker.run(awaiting);

            verify(observer).movedToUnconfirmed(any());
            verify(observer).writeLost();
            verify(observer, times(2)).waitEndedByDeadline("att", STEP_AGE);
        }

        @Test
        void a_wait_again_should_not_end_the_wait() {
            when(rule.decide(Step.ATTENDANCE_SENT, attendanceId(D1), null)).thenReturn(ExpiredWaitDecision.WAIT);
            when(rows.waitAgain(awaiting, WAIT)).thenReturn(true);

            worker.run(awaiting);

            verify(observer, never()).waitEndedByDeadline(any(), any());
            verify(observer, never()).writeLost();
        }
    }
}

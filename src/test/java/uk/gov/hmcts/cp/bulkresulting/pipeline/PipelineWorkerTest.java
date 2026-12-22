package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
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
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.saveId;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.saveRow;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.shareId;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.shareRow;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.InactiveOutcomeSource;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.UnreachableUnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.WaitAgainExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.Batches;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitDecision;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingCommands;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ResultDefinitions;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.StatusChange;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;

@ExtendWith(MockitoExtension.class)
class PipelineWorkerTest {

    private static final Duration WAIT = Duration.ofSeconds(60);
    private static final Duration WINDOW = Duration.ofSeconds(5);
    private static final Duration CALL_TIME = Duration.ofSeconds(17);
    private static final Duration RESERVE = Duration.ofSeconds(5);
    private static final Duration IDLE = Duration.ofSeconds(2);
    /** A whole call, then the write reserve, must fit before the deadline: the request may run to D less the reserve. */
    private static final Duration TIME_LEFT_NEEDED = CALL_TIME.plus(RESERVE);
    private static final Backoff BACKOFF = new Backoff(List.of(Duration.ofSeconds(5), Duration.ofSeconds(10)),
            Duration.ofMinutes(2), Duration.ofMinutes(15));
    /** 23:30 UTC on 30 June is 00:30 on 1 July in Europe/London (BST): the share's date is London's. */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-06-30T23:30:00Z"), ZoneOffset.UTC);
    private static final LocalDate LONDON_TODAY = LocalDate.of(2026, 7, 1);
    private static final CourtClerk CLERK = new CourtClerk(SUBMITTER, "Synthetic", "Clerk");
    private static final List<TemplateLine> TEMPLATE = List.of(
            new TemplateLine(UUID.fromString("10000000-0000-4000-8000-000000000001"),
                    List.of(UUID.fromString("10000000-0000-4000-8000-000000000002")),
                    UUID.fromString("20000000-0000-4000-8000-000000000001"), "PARENT", "Synthetic parent",
                    ResultLevel.OFFENCE, "F", null, null, List.of()),
            new TemplateLine(UUID.fromString("10000000-0000-4000-8000-000000000002"), List.of(),
                    UUID.fromString("20000000-0000-4000-8000-000000000002"), "CHILD", "Synthetic child",
                    ResultLevel.OFFENCE, "A", true, null, List.of()));

    private static final UUID PARENT_DEFINITION = UUID.fromString("20000000-0000-4000-8000-000000000001");
    private static final UUID CHILD_DEFINITION = UUID.fromString("20000000-0000-4000-8000-000000000002");
    /** Reference data's definitions of {@link #TEMPLATE}'s two lines: the child optional under the parent. */
    private static final Map<String, ResultDefinition> DEFINITIONS = Map.of(
            "PARENT", new ResultDefinition(PARENT_DEFINITION, "Synthetic group", List.of(),
                    List.of(new ResultDefinition.Child(CHILD_DEFINITION, "optional"))),
            "CHILD", new ResultDefinition(CHILD_DEFINITION, "Synthetic child group", List.of(), List.of()));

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
    @Mock
    private Batches batches;
    @Mock
    private ResultDefinitions definitions;

    private PipelineWorker worker;

    @BeforeEach
    void setUp() {
        worker = new PipelineWorker(rows, commands, batches, definitions, readStep, new PermissionSweep(rows), rule, move,
                new PipelineWorker.Settings(WAIT, WINDOW, CALL_TIME, RESERVE, IDLE, BACKOFF), observer, CLOCK);
    }

    private void shareable(final PipelineRow row, final boolean retry) {
        when(batches.shareBatch(PipelineFixtures.BULK)).thenReturn(new ShareBatch(TEMPLATE, CLERK));
        when(rows.recordShareSent(row, shareId(), WAIT)).thenReturn(Optional.of(4));
        when(rows.mayStillSend(row, 4, retry, TIME_LEFT_NEEDED)).thenReturn(true);
    }

    private void definitionsRead(final QueryResult<Map<String, ResultDefinition>> answer) {
        when(batches.shareBatch(PipelineFixtures.BULK)).thenReturn(new ShareBatch(TEMPLATE, CLERK));
        when(definitions.definitions(eq(PipelineFixtures.BULK), eq(List.of("PARENT", "CHILD")), eq(DAY), eq(SUBMITTER),
                anyLong()))
                .thenReturn(answer);
    }

    private void savable(final PipelineRow row, final boolean retry) {
        definitionsRead(new QueryResult.Ok<>(DEFINITIONS));
        when(rows.recordSaveSent(row, saveId(), WAIT)).thenReturn(Optional.of(4));
        when(rows.mayStillSend(row, 4, retry, TIME_LEFT_NEEDED)).thenReturn(true);
    }

    @Nested
    @DisplayName("The save, once the row is read (FR-025, FR-027; User Story 1 scenarios 1, 3, 4 and 6)")
    class SaveStep {

        private final PipelineRow row = saveRow(null, 0, false);

        @Test
        void run_at_read_should_read_the_definitions_then_record_and_send_the_save_as_the_submitter_at_l_plus_1() {
            savable(row, false);
            when(commands.save(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(row, 4)).thenReturn(true);

            worker.run(row);

            final ArgumentCaptor<SaveCommand> sent = ArgumentCaptor.forClass(SaveCommand.class);
            verify(commands).save(sent.capture(), any());
            assertThat(sent.getValue()).isEqualTo(new SaveCommand(SUBMITTER, saveId(), HEARING, DAY,
                    PipelineFixtures.VERSION_READ + 1, ((DraftBuilder.Built) DraftBuilder.lines(row.ref(),
                    row.readTargets(), TEMPLATE, DEFINITIONS, DAY)).lines()));
            assertThat(sent.getValue().resultLines()).as("two offences, two template lines").hasSize(4)
                    .allSatisfy(line -> assertThat(line.orderedDate()).isEqualTo(DAY));
            verify(rows).mayStillSend(row, 4, false, TIME_LEFT_NEEDED);
            verify(rows).release(row, 4);
            verify(observer).stepRunEnded(eq("save"), any());
            verify(commands, never()).share(any(), any());
            verify(commands, never()).attendance(any(), any());
        }

        @Test
        void the_save_should_be_recorded_as_sent_before_it_is_sent_and_its_window_start_before_that() {
            final long[] recordedAt = new long[1];
            definitionsRead(new QueryResult.Ok<>(DEFINITIONS));
            when(rows.recordSaveSent(row, saveId(), WAIT)).thenAnswer(invocation -> {
                recordedAt[0] = System.nanoTime();
                return Optional.of(4);
            });
            when(rows.mayStillSend(row, 4, false, TIME_LEFT_NEEDED)).thenReturn(true);
            when(commands.save(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(row, 4)).thenReturn(true);

            worker.run(row);

            final InOrder order = inOrder(definitions, rows, commands);
            order.verify(definitions).definitions(any(), any(), any(), any(), anyLong());
            order.verify(rows).recordSaveSent(row, saveId(), WAIT);
            order.verify(rows).mayStillSend(row, 4, false, TIME_LEFT_NEEDED);
            final ArgumentCaptor<SendWindow> window = ArgumentCaptor.forClass(SendWindow.class);
            order.verify(commands).save(any(), window.capture());
            assertThat(window.getValue().length()).isEqualTo(WINDOW);
            assertThat(window.getValue().preparedNanos()).isLessThanOrEqualTo(recordedAt[0]);
            assertThat(window.getValue().answerByNanos())
                    .isEqualTo(PipelineFixtures.DEADLINE_NANOS - RESERVE.toNanos());
        }

        @Test
        void a_lost_record_should_send_nothing() {
            definitionsRead(new QueryResult.Ok<>(DEFINITIONS));
            when(rows.recordSaveSent(row, saveId(), WAIT)).thenReturn(Optional.empty());

            worker.run(row);

            verify(rows).recordSaveSent(row, saveId(), WAIT);
            verifyNoInteractions(commands);
            verify(rows, never()).mayStillSend(any(), anyInt(), anyBoolean(), any());
            verify(observer).writeLost();
        }

        @Test
        void a_failed_pre_send_check_should_roll_back_without_sending() {
            definitionsRead(new QueryResult.Ok<>(DEFINITIONS));
            when(rows.recordSaveSent(row, saveId(), WAIT)).thenReturn(Optional.of(4));
            when(rows.mayStillSend(row, 4, false, TIME_LEFT_NEEDED)).thenReturn(false);
            when(rows.rollBackNotSent(any(), anyInt(), any(), any(), any())).thenReturn(true);

            worker.run(row);

            verifyNoInteractions(commands);
            verify(rows).rollBackNotSent(row, 4, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=save;failure=pre-send-check");
        }

        @Test
        void refused_should_be_not_eligible_not_permitted() {
            savable(row, false);
            when(commands.save(any(), any())).thenReturn(new CallResult.Refused(403));
            when(rows.finish(row, 4, FinalOutcome.NOT_PERMITTED, "step=save;dependency=hearing;status=403"))
                    .thenReturn(true);

            worker.run(row);

            verify(rows).finish(row, 4, FinalOutcome.NOT_PERMITTED, "step=save;dependency=hearing;status=403");
        }

        @Test
        void rejected_should_be_technical_failure_request_rejected_and_never_sent_again() {
            savable(row, false);
            when(commands.save(any(), any())).thenReturn(new CallResult.Rejected(400));
            when(rows.finish(row, 4, FinalOutcome.REQUEST_REJECTED, "step=save;dependency=hearing;status=400"))
                    .thenReturn(true);

            worker.run(row);

            verify(commands, times(1)).save(any(), any());
            verify(rows).finish(row, 4, FinalOutcome.REQUEST_REJECTED, "step=save;dependency=hearing;status=400");
        }

        @Test
        void not_sent_should_roll_back_and_back_off() {
            savable(row, false);
            when(commands.save(any(), any())).thenReturn(new CallResult.NotSent("failure=connection-refused"));
            when(rows.rollBackNotSent(any(), anyInt(), any(), any(), any())).thenReturn(true);

            worker.run(row);

            verify(rows).rollBackNotSent(row, 4, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=save;dependency=hearing;failure=connection-refused");
        }

        @Test
        void uncertain_should_wait_as_if_accepted_and_be_reported() {
            savable(row, false);
            when(commands.save(any(), any())).thenReturn(new CallResult.Uncertain("failure=reset"));
            when(rows.release(row, 4)).thenReturn(true);

            worker.run(row);

            verify(rows).release(row, 4);
            verify(observer).commandUncertain("save");
            verify(rows, never()).rollBackNotSent(any(), anyInt(), any(), any(), any());
        }

        @Test
        void a_retry_of_the_same_id_should_be_sent_as_a_retry() {
            final PipelineRow retried = saveRow(saveId(), 1, false);
            savable(retried, true);
            when(commands.save(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(retried, 4)).thenReturn(true);

            worker.run(retried);

            verify(rows).mayStillSend(retried, 4, true, TIME_LEFT_NEEDED);
        }

        @Test
        void a_retry_with_the_budget_spent_should_fail_with_no_read_and_no_call() {
            final PipelineRow spent = saveRow(saveId(), 1, true);
            when(rows.finish(spent, 3, FinalOutcome.DEPENDENCY_UNAVAILABLE, null)).thenReturn(true);

            worker.run(spent);

            verifyNoInteractions(commands, definitions);
            verify(rows).finish(spent, 3, FinalOutcome.DEPENDENCY_UNAVAILABLE, null);
        }

        @Test
        void a_template_line_with_no_definition_on_the_date_should_be_template_link_before_any_command() {
            definitionsRead(new QueryResult.Ok<>(Map.of("PARENT", DEFINITIONS.get("PARENT"))));
            when(rows.finish(row, 3, FinalOutcome.TEMPLATE_LINK,
                    "step=save;dependency=referencedata;failure=definition-missing")).thenReturn(true);

            worker.run(row);

            verifyNoInteractions(commands);
            verify(rows, never()).recordSaveSent(any(), any(), any());
            verify(rows).finish(row, 3, FinalOutcome.TEMPLATE_LINK,
                    "step=save;dependency=referencedata;failure=definition-missing");
            assertThat(FinalOutcome.TEMPLATE_LINK).isEqualTo(new FinalOutcome("TECHNICAL_FAILURE", "TEMPLATE_LINK"));
        }

        @Test
        void reference_data_refusing_the_submitter_should_be_not_permitted_with_no_command() {
            definitionsRead(new QueryResult.Refused<>(403));
            when(rows.finish(row, 3, FinalOutcome.NOT_PERMITTED, "step=save;dependency=referencedata;status=403"))
                    .thenReturn(true);

            worker.run(row);

            verifyNoInteractions(commands);
            verify(rows).finish(row, 3, FinalOutcome.NOT_PERMITTED, "step=save;dependency=referencedata;status=403");
        }

        @Test
        void the_definitions_should_be_answered_by_the_deadline_less_the_write_reserve_and_the_idle_limit() {
            savable(row, false);
            when(commands.save(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(row, 4)).thenReturn(true);

            worker.run(row);

            verify(definitions).definitions(PipelineFixtures.BULK, List.of("PARENT", "CHILD"), DAY, SUBMITTER,
                    row.deadlineNanos() - RESERVE.toNanos() - IDLE.toNanos());
        }

        @Test
        void reference_data_not_in_by_the_answer_by_time_should_back_off_with_no_command() {
            definitionsRead(new QueryResult.Unavailable<>("failure=deadline"));
            when(rows.backOff(any(), any(), any(), any(), anyBoolean())).thenReturn(true);

            worker.run(row);

            verifyNoInteractions(commands);
            verify(rows).backOff(row, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=save;dependency=referencedata;failure=deadline", true);
        }

        @Test
        void reference_data_unavailable_should_back_off_with_no_command() {
            definitionsRead(new QueryResult.Unavailable<>("status=503"));
            when(rows.backOff(any(), any(), any(), any(), anyBoolean())).thenReturn(true);

            worker.run(row);

            verifyNoInteractions(commands);
            verify(rows, never()).recordSaveSent(any(), any(), any());
            verify(rows).backOff(row, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=save;dependency=referencedata;status=503", true);
        }

        @Test
        void reference_data_unavailable_with_a_lost_back_off_should_change_nothing_more() {
            definitionsRead(new QueryResult.Unavailable<>("status=503"));
            when(rows.backOff(any(), any(), any(), any(), anyBoolean())).thenReturn(false);

            worker.run(row);

            verify(rows).backOff(row, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=save;dependency=referencedata;status=503", true);
            verifyNoInteractions(commands);
            verify(rows, never()).recordSaveSent(any(), any(), any());
            verify(rows, never()).finish(any(), anyInt(), any(), any());
            verify(rows, never()).release(any(), anyInt());
            verify(observer).writeLost();
        }

        @Test
        void a_row_at_read_with_no_version_read_should_fail_loudly_and_send_nothing() {
            final PipelineRow unversioned = new PipelineRow(row.ref(), row.rowVersion(), row.claimToken(), row.step(),
                    row.attempt(), row.attempts(), row.pendingDefendantId(), row.confirmedDefendantIds(),
                    row.commandCorrelationId(), row.repeatUsedCorrelationId(), row.readTargets(), row.inflightSlot(),
                    row.budgetSpent(), row.recheckPassed(), row.batch(), row.claimDeadlineAt(), row.deadlineNanos(),
                    row.stepAge(), null);

            assertThatThrownBy(() -> worker.run(unversioned)).isInstanceOf(IllegalStateException.class);

            verifyNoInteractions(commands, definitions);
            verify(rows, never()).recordSaveSent(any(), any(), any());
        }

        @Test
        void the_same_id_at_no_tries_should_be_sent_as_a_first_send() {
            final PipelineRow same = saveRow(saveId(), 0, false);
            savable(same, false);
            when(commands.save(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(same, 4)).thenReturn(true);

            worker.run(same);

            verify(rows).mayStillSend(same, 4, false, TIME_LEFT_NEEDED);
            verify(commands).save(any(), any());
        }

        @Test
        void reference_data_rejecting_the_read_should_be_request_rejected() {
            definitionsRead(new QueryResult.Rejected<>(400));
            when(rows.finish(row, 3, FinalOutcome.REQUEST_REJECTED, "step=save;dependency=referencedata;status=400"))
                    .thenReturn(true);

            worker.run(row);

            verifyNoInteractions(commands);
            verify(rows).finish(row, 3, FinalOutcome.REQUEST_REJECTED,
                    "step=save;dependency=referencedata;status=400");
        }

        @Test
        void an_unreadable_reference_data_answer_should_be_unreadable_response() {
            definitionsRead(new QueryResult.Unreadable<>());
            when(rows.finish(row, 3, FinalOutcome.UNREADABLE_RESPONSE,
                    "step=save;dependency=referencedata;failure=unreadable")).thenReturn(true);

            worker.run(row);

            verifyNoInteractions(commands);
            verify(rows).finish(row, 3, FinalOutcome.UNREADABLE_RESPONSE,
                    "step=save;dependency=referencedata;failure=unreadable");
        }

        @Test
        void a_save_recorded_as_sent_and_past_its_deadline_should_never_be_sent_again_even_on_a_repeat() {
            final PipelineRow sent = row(Step.DRAFT_SENT, null, List.of(), saveId(), 0, false);
            when(rule.decide(Step.DRAFT_SENT, saveId(), null)).thenReturn(ExpiredWaitDecision.REPEAT);
            when(rows.waitAgain(sent, WAIT)).thenReturn(true);

            worker.run(sent);

            verify(rule).decide(Step.DRAFT_SENT, saveId(), null);
            verifyNoInteractions(commands, definitions);
            verify(rows).waitAgain(sent, WAIT);
            verify(rows, never()).recordRepeatSent(any(), any());
            verify(observer).stepRunEnded(eq("save"), any());
        }

        @Test
        void a_save_whose_wait_the_rule_ends_should_be_told_as_the_saves() {
            final PipelineRow sent = row(Step.DRAFT_SENT, null, List.of(), saveId(), 0, false);
            when(rule.decide(Step.DRAFT_SENT, saveId(), null)).thenReturn(ExpiredWaitDecision.UNCONFIRM);
            when(move.moveToUnconfirmed(sent.ref(), sent.rowVersion(), sent.claimToken())).thenReturn(true);

            worker.run(sent);

            verifyNoInteractions(commands);
            verify(observer).waitEndedByDeadline("save", STEP_AGE);
        }
    }

    private void sendable(final PipelineRow row, final String id, final UUID defendant) {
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
        void a_day_shared_by_this_batch_should_finish_success_with_the_sharer_and_date() {
            final UUID clerk = UUID.randomUUID();
            when(readStep.read(unread)).thenReturn(new ReadDecision.Succeeded(clerk, DAY));
            when(rows.finishSuccess(unread, 3, clerk, DAY)).thenReturn(true);

            final List<String> logs = CapturedLogs.during(() -> {
                worker.run(unread);
                return null;
            });

            verify(rows).finishSuccess(unread, 3, clerk, DAY);
            verify(observer, never()).writeLost();
            assertThat(logs).as("the run is logged as SUCCESS, never with who shared it")
                    .anyMatch(line -> line.contains("result=SUCCESS")).noneMatch(line -> line.contains(clerk.toString()));
            verifyNoInteractions(commands);
        }

        @Test
        void a_day_shared_elsewhere_should_finish_with_the_sharer_and_date() {
            final UUID clerk = UUID.randomUUID();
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

    @Nested
    @DisplayName("The share, once every defendant's attendance is confirmed (FR-031, User Story 1 scenarios 2-6)")
    class Share {

        private final PipelineRow row = shareRow(Step.ATTENDANCE_SENT, attendanceId(D2), 0, false);

        @Test
        void run_should_record_then_send_the_share_as_the_submitter_at_l_plus_1_with_the_lines() {
            shareable(row, false);
            when(commands.share(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(row, 4)).thenReturn(true);

            worker.run(row);

            final ArgumentCaptor<ShareCommand> sent = ArgumentCaptor.forClass(ShareCommand.class);
            verify(commands).share(sent.capture(), any());
            assertThat(sent.getValue()).isEqualTo(new ShareCommand(SUBMITTER, shareId(), HEARING, DAY,
                    PipelineFixtures.VERSION_READ + 1, CLERK, ShareLineBuilder.lines(row.ref(), row.readTargets(),
                    TEMPLATE, DAY, LONDON_TODAY, CLERK)));
            assertThat(sent.getValue().resultLines()).as("two offences, two template lines").hasSize(4)
                    .allSatisfy(line -> {
                        assertThat(line.orderedDate()).isEqualTo(DAY);
                        assertThat(line.sharedDate()).as("today in Europe/London").isEqualTo(LONDON_TODAY);
                        assertThat(line.delegatedPowers()).isEqualTo(CLERK);
                    });
            verify(rows).mayStillSend(row, 4, false, TIME_LEFT_NEEDED);
            verify(rows).release(row, 4);
            verify(rows, never()).recordAttendanceSent(any(), any(), any(), any());
        }

        @Test
        void the_share_should_be_recorded_as_sent_before_it_is_sent_and_its_window_start_before_that() {
            final long[] recordedAt = new long[1];
            when(batches.shareBatch(PipelineFixtures.BULK)).thenReturn(new ShareBatch(TEMPLATE, CLERK));
            when(rows.recordShareSent(row, shareId(), WAIT)).thenAnswer(invocation -> {
                recordedAt[0] = System.nanoTime();
                return Optional.of(4);
            });
            when(rows.mayStillSend(row, 4, false, TIME_LEFT_NEEDED)).thenReturn(true);
            when(commands.share(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(row, 4)).thenReturn(true);

            worker.run(row);

            final InOrder order = inOrder(rows, commands);
            order.verify(rows).recordShareSent(row, shareId(), WAIT);
            order.verify(rows).mayStillSend(row, 4, false, TIME_LEFT_NEEDED);
            final ArgumentCaptor<SendWindow> window = ArgumentCaptor.forClass(SendWindow.class);
            order.verify(commands).share(any(), window.capture());
            assertThat(window.getValue().length()).isEqualTo(WINDOW);
            assertThat(window.getValue().preparedNanos()).isLessThanOrEqualTo(recordedAt[0]);
            assertThat(window.getValue().answerByNanos())
                    .isEqualTo(PipelineFixtures.DEADLINE_NANOS - RESERVE.toNanos());
        }

        @Test
        void a_lost_record_should_send_nothing() {
            when(batches.shareBatch(PipelineFixtures.BULK)).thenReturn(new ShareBatch(TEMPLATE, CLERK));
            when(rows.recordShareSent(row, shareId(), WAIT)).thenReturn(Optional.empty());

            worker.run(row);

            verifyNoInteractions(commands);
            verify(rows, never()).mayStillSend(any(), anyInt(), anyBoolean(), any());
            verify(observer).writeLost();
        }

        @Test
        void a_failed_pre_send_check_should_roll_back_without_sending() {
            when(batches.shareBatch(PipelineFixtures.BULK)).thenReturn(new ShareBatch(TEMPLATE, CLERK));
            when(rows.recordShareSent(row, shareId(), WAIT)).thenReturn(Optional.of(4));
            when(rows.mayStillSend(row, 4, false, TIME_LEFT_NEEDED)).thenReturn(false);

            worker.run(row);

            verifyNoInteractions(commands);
            verify(rows).rollBackNotSent(row, 4, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=share;failure=pre-send-check");
        }

        @Test
        void refused_should_be_not_eligible_not_permitted() {
            shareable(row, false);
            when(commands.share(any(), any())).thenReturn(new CallResult.Refused(403));
            when(rows.finish(row, 4, FinalOutcome.NOT_PERMITTED, "step=share;dependency=hearing;status=403"))
                    .thenReturn(true);

            worker.run(row);

            verify(rows).finish(row, 4, FinalOutcome.NOT_PERMITTED, "step=share;dependency=hearing;status=403");
        }

        @Test
        void rejected_should_be_technical_failure_request_rejected() {
            shareable(row, false);
            when(commands.share(any(), any())).thenReturn(new CallResult.Rejected(409));
            when(rows.finish(row, 4, FinalOutcome.REQUEST_REJECTED, "step=share;dependency=hearing;status=409"))
                    .thenReturn(true);

            worker.run(row);

            verify(rows).finish(row, 4, FinalOutcome.REQUEST_REJECTED, "step=share;dependency=hearing;status=409");
        }

        @Test
        void not_sent_should_roll_back_and_back_off() {
            shareable(row, false);
            when(commands.share(any(), any())).thenReturn(new CallResult.NotSent("failure=connection-refused"));

            worker.run(row);

            verify(rows).rollBackNotSent(row, 4, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=share;dependency=hearing;failure=connection-refused");
        }

        @Test
        void uncertain_should_wait_as_if_accepted_and_be_reported() {
            shareable(row, false);
            when(commands.share(any(), any())).thenReturn(new CallResult.Uncertain("failure=reset"));
            when(rows.release(row, 4)).thenReturn(true);

            worker.run(row);

            verify(rows).release(row, 4);
            verify(observer).commandUncertain("share");
            verify(rows, never()).rollBackNotSent(any(), anyInt(), any(), any(), any());
        }

        @Test
        void a_retry_of_the_same_share_should_be_sent_as_a_retry_with_the_same_id() {
            final PipelineRow retry = shareRow(Step.ATTENDANCE_SENT, shareId(), 2, false);
            shareable(retry, true);
            when(commands.share(any(), any())).thenReturn(new CallResult.NotSent("failure=timeout"));

            worker.run(retry);

            verify(rows).recordShareSent(retry, shareId(), WAIT);
            verify(rows).rollBackNotSent(retry, 4, Duration.ofMinutes(2), Duration.ofMinutes(15),
                    "step=share;dependency=hearing;failure=timeout");
        }

        @Test
        void a_retry_with_the_budget_spent_should_fail_with_no_call() {
            final PipelineRow spent = shareRow(Step.ATTENDANCE_SENT, shareId(), 1, true);
            when(rows.finish(spent, 3, FinalOutcome.DEPENDENCY_UNAVAILABLE, null)).thenReturn(true);

            worker.run(spent);

            verifyNoInteractions(commands);
            verify(rows, never()).recordShareSent(any(), any(), any());
            verify(rows).finish(spent, 3, FinalOutcome.DEPENDENCY_UNAVAILABLE, null);
        }

        @Test
        void a_share_of_a_row_not_read_should_be_a_fault_with_nothing_written() {
            final PipelineRow unread = new PipelineRow(row.ref(), row.rowVersion(), row.claimToken(), row.step(),
                    row.attempt(), row.attempts(), null, row.confirmedDefendantIds(), row.commandCorrelationId(), null,
                    row.readTargets(), row.inflightSlot(), false, true, row.batch(), row.claimDeadlineAt(),
                    row.deadlineNanos(), row.stepAge(), null);

            assertThatThrownBy(() -> worker.run(unread)).isInstanceOf(IllegalStateException.class);

            verifyNoInteractions(commands);
            verify(rows, never()).recordShareSent(any(), any(), any());
        }

        @Test
        void a_store_fault_reading_the_batch_should_escape_with_nothing_written_or_sent() {
            when(batches.shareBatch(PipelineFixtures.BULK))
                    .thenThrow(new IllegalStateException("A batch at the share has no clerk profile"));

            assertThatThrownBy(() -> worker.run(row)).isInstanceOf(IllegalStateException.class);

            verifyNoInteractions(commands);
            verify(rows, never()).recordShareSent(any(), any(), any());
        }

        @Test
        void a_template_link_to_no_line_should_escape_with_nothing_written_or_sent() {
            final TemplateLine dangling = new TemplateLine(UUID.fromString("10000000-0000-4000-8000-0000000000aa"),
                    List.of(UUID.fromString("10000000-0000-4000-8000-0000000000bb")), UUID.randomUUID(), "WDN",
                    "Synthetic withdrawn", ResultLevel.OFFENCE, "F", null, null, List.of());
            when(batches.shareBatch(PipelineFixtures.BULK)).thenReturn(new ShareBatch(List.of(dangling), CLERK));

            assertThatThrownBy(() -> worker.run(row)).isInstanceOf(IllegalStateException.class);

            verifyNoInteractions(commands);
            verify(rows, never()).recordShareSent(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("A share recorded as sent waits for its outcome (FR-032, FR-033, FR-036)")
    class ShareSent {

        private final PipelineRow sent = shareRow(Step.SHARE_SENT, shareId(), 0, false);

        @Test
        void wait_should_be_due_one_event_wait_later_with_no_call() {
            when(rule.decide(Step.SHARE_SENT, shareId(), null)).thenReturn(ExpiredWaitDecision.WAIT);
            when(rows.waitAgain(sent, WAIT)).thenReturn(true);

            worker.run(sent);

            verify(rows).waitAgain(sent, WAIT);
            verifyNoInteractions(commands, move, batches);
            verify(observer).stepRunEnded(eq("share"), any(Duration.class));
        }

        @Test
        void unconfirm_should_use_the_move_and_report_the_share_wait_ended() {
            when(rule.decide(Step.SHARE_SENT, shareId(), null)).thenReturn(ExpiredWaitDecision.UNCONFIRM);
            when(move.moveToUnconfirmed(sent.ref(), 3, PipelineFixtures.TOKEN)).thenReturn(true);

            worker.run(sent);

            verify(observer).waitEndedByDeadline("share", STEP_AGE);
            verify(observer).movedToUnconfirmed(new StatusChange(StatusChange.WORKER,
                    new BulkRef(PipelineFixtures.BULK, PipelineFixtures.BULK), HEARING, "IN_PROGRESS", "UNCONFIRMED",
                    Step.SHARE_SENT, 1, null, null, null));
            verifyNoInteractions(commands);
        }

        @Test
        void a_repeat_should_never_send_a_share_again_in_the_attempt() {
            when(rule.decide(Step.SHARE_SENT, shareId(), null)).thenReturn(ExpiredWaitDecision.REPEAT);
            when(rows.waitAgain(sent, WAIT)).thenReturn(true);

            worker.run(sent);

            verifyNoInteractions(commands, batches);
            verify(rows, never()).recordRepeatSent(any(), any());
            verify(rows).waitAgain(sent, WAIT);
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
            final PipelineRow sharing = shareRow(Step.ATTENDANCE_SENT, attendanceId(D2), 0, false);
            shareable(sharing, false);
            when(commands.share(any(), any())).thenReturn(new CallResult.Accepted());
            when(rows.release(sharing, 4)).thenReturn(true);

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
        void a_lost_success_move_should_be_reported() {
            final PipelineRow unread = row(null, null, List.of(), null, 0, false);
            final UUID clerk = UUID.randomUUID();
            when(readStep.read(unread)).thenReturn(new ReadDecision.Succeeded(clerk, DAY));
            when(rows.finishSuccess(unread, 3, clerk, DAY)).thenReturn(false);

            worker.run(unread);

            verify(observer).writeLost();
        }

        @Test
        void a_lost_shared_elsewhere_move_should_be_reported() {
            final PipelineRow unread = row(null, null, List.of(), null, 0, false);
            final UUID clerk = UUID.randomUUID();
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

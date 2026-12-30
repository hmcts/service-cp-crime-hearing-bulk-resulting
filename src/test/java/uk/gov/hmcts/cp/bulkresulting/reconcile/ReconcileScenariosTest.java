package uk.gov.hmcts.cp.bulkresulting.reconcile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitDecision;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;

/**
 * The reconcile journeys of a hearing whose outcome never arrives, one case per scenario, as plain unit tests: the
 * real {@link ReconcileDecider} inside a real {@link ReconcileRunner}, with the store, hearing's record and the
 * observer mocked, and the real {@link ReconcileExpiredWaitRule} called directly for the move to UNCONFIRMED. Rows
 * are only those the store can hold: an UNCONFIRMED row stopped at DRAFT_SENT, ATTENDANCE_SENT or SHARE_SENT, and
 * a resumed one at attempt 2. Each case shows the decision a run makes and what it writes
 * through the store, and that no hearing is shared twice or resumed more than once. What the store's writes do to
 * the database (slots freed, batch status and counts, search hiding a row) is outside a mock and is covered by the
 * integration suites. Every fixture is synthetic.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Reconcile scenarios for a hearing whose outcome never arrives")
class ReconcileScenariosTest {

    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-00000000c001");
    private static final UUID HEARING_1 = UUID.fromString("a0000000-0000-4000-8000-00000000c001");
    private static final UUID HEARING_2 = UUID.fromString("a0000000-0000-4000-8000-00000000c002");
    private static final UUID OFFENCE_1 = UUID.fromString("f0000000-0000-4000-8000-00000000c001");
    private static final UUID OFFENCE_2 = UUID.fromString("f0000000-0000-4000-8000-00000000c002");
    private static final UUID DEFENDANT = UUID.fromString("d0000000-0000-4000-8000-00000000c001");
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-77777777c001");
    private static final UUID CLERK = UUID.fromString("cccccccc-cccc-4ccc-8ccc-00000000c001");
    private static final UUID CLERK_LINE_1 = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-00000000c001");
    private static final UUID CLERK_LINE_2 = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-00000000c002");
    private static final LocalDate HEARING_DATE = LocalDate.parse("2026-12-01");
    /** The start of the hearing date in Europe/London, as {@code shared_at} records a shared day (GMT in December). */
    private static final Instant HEARING_DAY_START = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant SUBMITTED = Instant.parse("2026-12-01T10:00:00Z");
    private static final Instant LOCKED_AT = Instant.parse("2026-12-01T10:05:00Z");
    private static final Duration MOST = Duration.ofSeconds(255);
    private static final Duration MARGIN = Duration.ofSeconds(30);
    private static final long ACQUIRED = 1_000_000_000_000L;
    private static final int VERSION_READ = 2;
    private static final int TEMPLATE_LINES = 1;
    private static final String CORRELATION = BULK + ":" + HEARING_1 + ":2026-12-01:1:save";
    private static final ReadOutcome NOT_SHARED = new ReadOutcome.ShareLines(List.of());

    @Mock
    private ReconcileStore store;
    @Mock
    private HearingRecordReader reader;
    @Mock
    private ReconcileObserver observer;

    private final AtomicLong clock = new AtomicLong(ACQUIRED);
    private final RunLease lease = new RunLease(LOCKED_AT, LOCKED_AT.plus(MOST),
            "pod-a/0f0f0f0f-0000-4000-8000-00000000c001", MARGIN, ACQUIRED);

    /**
     * The starting values (dev team decision, 23 Dec 2026) as {@code application.yaml} gives them: interval 5 min,
     * budget 30 min, a 255 s lease held at least 30 s with a 30 s margin, timeouts 2 s and 10 s, 10 reads in flight,
     * 10 give-up checks a run (50 at most), a 24 h verification period and a 60 s event wait.
     */
    private static ReconcileSettings settings() {
        return new ReconcileSettings(Duration.ofMinutes(5), Duration.ofMinutes(30), MOST, Duration.ofSeconds(30),
                MARGIN, Duration.ofSeconds(2), Duration.ofSeconds(10), 10, 10, 50, Duration.ofHours(24),
                Duration.ofSeconds(60));
    }

    @Test
    @DisplayName("The scenarios' settings are ones start-up accepts")
    void the_settings_should_be_ones_start_up_accepts() {
        assertThat(ReconcileSettingsRules.violations(settings())).isEmpty();
    }

    private ReconcileRunner runner() {
        return new ReconcileRunner(store, reader, new ReconcileDecider(), observer, settings(), clock::get);
    }

    /** The counts the run's one {@code runFinished} gave, the run having completed. */
    private RunCounts completed() {
        final ArgumentCaptor<RunCounts> counts = ArgumentCaptor.forClass(RunCounts.class);
        verify(observer, times(1)).runFinished(any(), eq(RunOutcome.COMPLETED), any(), any(), counts.capture());
        return counts.getValue();
    }

    /** No write through the store at all: nothing settled, given up, resumed or resent. */
    private void nothingWritten() {
        verify(store, never()).settle(any(), any(), any());
        verify(store, never()).giveUp(any(), any(), any(), any());
        verify(store, never()).resume(any(), any(), any());
        verify(store, never()).resendSave(any(), any());
    }

    /** No command sent again for the hearing: neither a resume nor a save resend. */
    private void neverSentAgain() {
        verify(store, never()).resume(any(), any(), any());
        verify(store, never()).resendSave(any(), any());
    }

    /**
     * This batch's own result line for the offence, shared on the hearing date, with no sharer given: SUCCESS must
     * take its sharer from the batch's submitter, not from the line.
     */
    private static ShareLine bulksLine(final UUID hearingId, final UUID offenceId) {
        return new ShareLine(ResultLineIds.lineId(BULK, hearingId, offenceId, 0), offenceId, HEARING_DATE, null);
    }

    /** A clerk's own result line for the offence, shared on the hearing date. */
    private static ShareLine clerksLine(final UUID lineId, final UUID offenceId) {
        return new ShareLine(lineId, offenceId, HEARING_DATE, CLERK);
    }

    private static ReadOutcome shared(final ShareLine... lines) {
        return new ReadOutcome.ShareLines(List.of(lines));
    }

    /** The phase of an UNCONFIRMED row's life the database's clock puts it in, as the store reads it. */
    private enum Phase {
        /** Moved to UNCONFIRMED just now: within its settle delay. */
        JUST_MOVED(false, false, false),
        /** Past its settle delay, within its 30-minute budget. */
        SETTLED_IN(true, false, false),
        /**
         * Back in UNCONFIRMED after a resume or resend: its budget ended but within its new settle delay, so its
         * give-up deadline (the later of the two) not yet passed.
         */
        BUDGET_ENDED(false, true, false),
        /** Its budget ended and its give-up deadline passed. */
        PAST_DEADLINE(true, true, true);

        private final boolean settleDelayPassed;
        private final boolean budgetEnded;
        private final boolean deadlinePassed;

        Phase(final boolean settleDelayPassed, final boolean budgetEnded, final boolean deadlinePassed) {
            this.settleDelayPassed = settleDelayPassed;
            this.budgetEnded = budgetEnded;
            this.deadlinePassed = deadlinePassed;
        }
    }

    /**
     * An UNCONFIRMED row of this batch for the hearing, over two target offences and a one-line template, unparked,
     * as the store reads it.
     */
    private static UnconfirmedRow row(final UUID hearingId, final Step step, final int attempt,
                                      final List<UUID> confirmedDefendants, final boolean shareSent,
                                      final boolean ownedAtNextVersion, final Instant resumedAt, final Phase phase) {
        return new UnconfirmedRow(BULK, null, hearingId, 3, step, attempt, VERSION_READ, Set.of(OFFENCE_1, OFFENCE_2),
                confirmedDefendants, shareSent, CORRELATION, Park.NONE, null, resumedAt, SUBMITTED, SUBMITTED, SUBMITTER,
                HEARING_DATE, TEMPLATE_LINES, ownedAtNextVersion, phase.settleDelayPassed, phase.budgetEnded,
                phase.deadlinePassed);
    }

    /** A row at its save, never resumed, at attempt 1. */
    private static UnconfirmedRow atSave(final UUID hearingId, final Phase phase) {
        return row(hearingId, Step.DRAFT_SENT, 1, List.of(), false, false, null, phase);
    }

    @Nested
    @DisplayName("1. No outcome arrives")
    class NoOutcomeArrives {

        @Test
        @DisplayName("Each hearing's save whose wait expires is moved to UNCONFIRMED, never kept waiting or repeated")
        void an_expired_save_wait_should_move_each_hearing_to_unconfirmed() {
            final ReconcileExpiredWaitRule rule = new ReconcileExpiredWaitRule();

            assertThat(List.of(HEARING_1, HEARING_2))
                    .extracting(hearing -> rule.decide(Step.DRAFT_SENT, BULK + ":" + hearing + ":2026-12-01:1:save",
                            null))
                    .containsExactly(ExpiredWaitDecision.UNCONFIRM, ExpiredWaitDecision.UNCONFIRM);
        }

        @Test
        @DisplayName("A run within the settle delay leaves both UNCONFIRMED at DRAFT_SENT: nothing settled, given up, "
                + "resumed or resent, and no draft read")
        void a_run_within_the_settle_delay_should_leave_both_rows_as_they_are() {
            when(store.unconfirmed()).thenReturn(List.of(atSave(HEARING_1, Phase.JUST_MOVED),
                    atSave(HEARING_2, Phase.JUST_MOVED)));
            when(reader.readShare(any())).thenReturn(NOT_SHARED);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            nothingWritten();
            verify(reader, never()).readDraft(any());
            assertThat(completed()).isEqualTo(new RunCounts(Map.of(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
        }
    }

    @Nested
    @DisplayName("2. Give up")
    class GiveUp {

        @Test
        @DisplayName("Within its budget an unshared hearing that cannot be resumed (stopped at its share, no ownership "
                + "record, never resumed) is left as it is, its draft never read")
        void an_unshared_hearing_within_its_budget_should_be_left() {
            when(store.unconfirmed()).thenReturn(List.of(row(HEARING_1, Step.SHARE_SENT, 1, List.of(DEFENDANT), true,
                    false, null, Phase.SETTLED_IN)));
            when(reader.readShare(any())).thenReturn(NOT_SHARED);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(reader, never()).readDraft(any());
            nothingWritten();
        }

        @Test
        @DisplayName("Resumed and back in UNCONFIRMED with its budget ended but within its settle delay, so before its "
                + "give-up deadline: not given up yet")
        void an_unshared_hearing_whose_budget_ended_before_its_deadline_should_not_be_given_up() {
            when(store.unconfirmed()).thenReturn(List.of(row(HEARING_1, Step.ATTENDANCE_SENT, 2, List.of(), false,
                    true, Instant.parse("2026-12-01T10:29:30Z"), Phase.BUDGET_ENDED)));
            when(reader.readShare(any())).thenReturn(NOT_SHARED);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(reader, never()).readDraft(any());
            nothingWritten();
        }

        @Test
        @DisplayName("Past its deadline, its day read not shared: given up once as NOT_SHARED, OUTCOME_NOT_CONFIRMED, "
                + "verified by that read; no draft read and nothing sent again")
        void an_unshared_hearing_past_its_deadline_should_be_given_up_verified() {
            final UnconfirmedRow row = atSave(HEARING_1, Phase.PAST_DEADLINE);
            when(store.unconfirmed()).thenReturn(List.of(row));
            when(reader.readShare(any())).thenReturn(NOT_SHARED);
            when(store.giveUp(any(), any(), any(), any())).thenReturn(true);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(store, times(1)).giveUp(lease, row, new RowDecision.GiveUp(ReconcileStatus.NOT_SHARED,
                    ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.VERIFIED), observer);
            verify(reader, never()).readDraft(any());
            neverSentAgain();
            assertThat(completed().givenUpVerified()).isEqualTo(1);
        }

        @Test
        @DisplayName("Past its deadline, hearing's record unreadable: given up as NOT_SHARED, OUTCOME_NOT_CONFIRMED, "
                + "unverified, so it is checked again later; never counted as not shared")
        void a_hearing_whose_read_fails_past_its_deadline_should_be_given_up_unverified() {
            final UnconfirmedRow row = atSave(HEARING_1, Phase.PAST_DEADLINE);
            when(store.unconfirmed()).thenReturn(List.of(row));
            when(reader.readShare(any())).thenReturn(new ReadOutcome.Failed("connect"));
            when(store.giveUp(any(), any(), any(), any())).thenReturn(true);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(store, times(1)).giveUp(lease, row, new RowDecision.GiveUp(ReconcileStatus.NOT_SHARED,
                    ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.UNVERIFIED), observer);
            neverSentAgain();
            assertThat(completed().givenUpUnverified()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("3. Shared by a clerk")
    class SharedByAClerk {

        @Test
        @DisplayName("Every target shared with the clerk's own lines: settled once as SHARED_ELSEWHERE by the clerk "
                + "on the hearing day, with no draft read and nothing sent again")
        void a_day_the_clerk_shared_should_settle_shared_elsewhere() {
            final UnconfirmedRow row = atSave(HEARING_1, Phase.SETTLED_IN);
            when(store.unconfirmed()).thenReturn(List.of(row));
            when(reader.readShare(any())).thenReturn(shared(clerksLine(CLERK_LINE_1, OFFENCE_1),
                    clerksLine(CLERK_LINE_2, OFFENCE_2)));
            when(store.settle(any(), any(), any())).thenReturn(true);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(store, times(1)).settle(lease, row,
                    new RowDecision.Settle(ReconcileStatus.SHARED_ELSEWHERE, CLERK, HEARING_DAY_START));
            verify(reader, never()).readDraft(any());
            neverSentAgain();
            assertThat(completed().settledByStatus()).isEqualTo(Map.of("SHARED_ELSEWHERE", 1));
        }

        @Test
        @DisplayName("The clerk's share wins over the give-up: past the deadline the day still settles "
                + "SHARED_ELSEWHERE, never NOT_SHARED")
        void a_day_the_clerk_shared_past_the_deadline_should_still_settle_shared_elsewhere() {
            final UnconfirmedRow row = atSave(HEARING_1, Phase.PAST_DEADLINE);
            when(store.unconfirmed()).thenReturn(List.of(row));
            when(reader.readShare(any())).thenReturn(shared(clerksLine(CLERK_LINE_1, OFFENCE_1),
                    clerksLine(CLERK_LINE_2, OFFENCE_2)));
            when(store.settle(any(), any(), any())).thenReturn(true);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(store, times(1)).settle(lease, row,
                    new RowDecision.Settle(ReconcileStatus.SHARED_ELSEWHERE, CLERK, HEARING_DAY_START));
            verify(store, never()).giveUp(any(), any(), any(), any());
        }
    }

    @Nested
    @DisplayName("4. Shared, but the event was lost")
    class SharedButTheEventWasLost {

        @Test
        @DisplayName("Every target shared with this batch's own lines: settled once as SUCCESS with the batch's "
                + "submitter as shared_by, and never shared again")
        void a_day_bulk_shared_should_settle_success_with_the_submitter() {
            final UnconfirmedRow row = row(HEARING_1, Step.SHARE_SENT, 1, List.of(DEFENDANT), true, true, null,
                    Phase.SETTLED_IN);
            when(store.unconfirmed()).thenReturn(List.of(row));
            when(reader.readShare(any())).thenReturn(shared(bulksLine(HEARING_1, OFFENCE_1),
                    bulksLine(HEARING_1, OFFENCE_2)));
            when(store.settle(any(), any(), any())).thenReturn(true);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(store, times(1)).settle(lease, row,
                    new RowDecision.Settle(ReconcileStatus.SUCCESS, SUBMITTER, HEARING_DAY_START));
            verify(reader, never()).readDraft(any());
            neverSentAgain();
            assertThat(completed().settledByStatus()).isEqualTo(Map.of("SUCCESS", 1));
        }

        @Test
        @DisplayName("Even past its deadline a day bulk shared settles SUCCESS: it is never given up or resent")
        void a_day_bulk_shared_past_its_deadline_should_still_settle_success() {
            final UnconfirmedRow row = row(HEARING_1, Step.SHARE_SENT, 1, List.of(DEFENDANT), true, true, null,
                    Phase.PAST_DEADLINE);
            when(store.unconfirmed()).thenReturn(List.of(row));
            when(reader.readShare(any())).thenReturn(shared(bulksLine(HEARING_1, OFFENCE_1),
                    bulksLine(HEARING_1, OFFENCE_2)));
            when(store.settle(any(), any(), any())).thenReturn(true);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(store, times(1)).settle(lease, row,
                    new RowDecision.Settle(ReconcileStatus.SUCCESS, SUBMITTER, HEARING_DAY_START));
            verify(store, never()).giveUp(any(), any(), any(), any());
            neverSentAgain();
        }
    }

    @Nested
    @DisplayName("5. Resume after a confirmed save")
    class ResumeAfterAConfirmedSave {

        @Test
        @DisplayName("Stopped at its attendance with nobody confirmed, not shared, hearing's draft at the next version "
                + "and recorded as bulk's: resumed once at DRAFT_SAVED, so attendance and share are left to send")
        void a_confirmed_save_should_be_resumed_once_after_the_save() {
            final UnconfirmedRow row = row(HEARING_1, Step.ATTENDANCE_SENT, 1, List.of(), false, true, null,
                    Phase.SETTLED_IN);
            when(store.unconfirmed()).thenReturn(List.of(row));
            when(reader.readShare(any())).thenReturn(NOT_SHARED);
            when(reader.readDraft(any())).thenReturn(new ReadOutcome.DraftAnswer(
                    new HearingDraft.Versioned(VERSION_READ + 1)));
            when(store.resume(any(), any(), any())).thenReturn(true);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(store, times(1)).resume(lease, row, new RowDecision.Resume(Step.DRAFT_SAVED));
            verify(reader, times(1)).readDraft(any());
            verify(store, never()).resendSave(any(), any());
            assertThat(completed().resumed()).isEqualTo(1);
        }

        @Test
        @DisplayName("Stopped at its share with the defendant's attendance confirmed: resumed once at ATTENDANCE_SENT, "
                + "so only the share is left to send")
        void a_confirmed_attendance_should_be_resumed_at_attendance() {
            final UnconfirmedRow row = row(HEARING_1, Step.SHARE_SENT, 1, List.of(DEFENDANT), true, true, null,
                    Phase.SETTLED_IN);
            when(store.unconfirmed()).thenReturn(List.of(row));
            when(reader.readShare(any())).thenReturn(NOT_SHARED);
            when(reader.readDraft(any())).thenReturn(new ReadOutcome.DraftAnswer(
                    new HearingDraft.Versioned(VERSION_READ + 1)));
            when(store.resume(any(), any(), any())).thenReturn(true);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(store, times(1)).resume(lease, row, new RowDecision.Resume(Step.ATTENDANCE_SENT));
        }

        @Test
        @DisplayName("Back in UNCONFIRMED after its resume (attempt 2, resumed_at set): never resumed again and its "
                + "draft not read; given up at its deadline instead")
        void a_row_already_resumed_should_never_be_resumed_again() {
            final Instant resumedAt = Instant.parse("2026-12-01T10:05:01Z");
            final UnconfirmedRow withinBudget = row(HEARING_1, Step.ATTENDANCE_SENT, 2, List.of(), false, true,
                    resumedAt, Phase.SETTLED_IN);
            final UnconfirmedRow pastDeadline = row(HEARING_1, Step.ATTENDANCE_SENT, 2, List.of(), false, true,
                    resumedAt, Phase.PAST_DEADLINE);
            when(reader.readShare(any())).thenReturn(NOT_SHARED);
            when(store.giveUp(any(), any(), any(), any())).thenReturn(true);

            when(store.unconfirmed()).thenReturn(List.of(withinBudget));
            runner().run(lease);
            when(store.unconfirmed()).thenReturn(List.of(pastDeadline));
            runner().run(lease);

            verify(reader, never()).readDraft(any());
            neverSentAgain();
            verify(store, times(1)).giveUp(lease, pastDeadline, new RowDecision.GiveUp(ReconcileStatus.NOT_SHARED,
                    ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.VERIFIED), observer);
        }

        @Test
        @DisplayName("A draft at the next version not recorded as bulk's is no confirmed save: not resumed, its draft "
                + "not read")
        void a_draft_not_recorded_as_bulks_should_not_be_resumed() {
            final UnconfirmedRow row = row(HEARING_1, Step.ATTENDANCE_SENT, 1, List.of(), false, false, null,
                    Phase.SETTLED_IN);
            when(store.unconfirmed()).thenReturn(List.of(row));
            when(reader.readShare(any())).thenReturn(NOT_SHARED);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(reader, never()).readDraft(any());
            nothingWritten();
        }
    }

    @Nested
    @DisplayName("6. Save never reached hearing")
    class SaveNeverReachedHearing {

        @Test
        @DisplayName("At DRAFT_SENT, not shared, hearing's draft still at the version bulk read: the save is sent "
                + "once more")
        void a_save_that_never_landed_should_be_resent_once() {
            final UnconfirmedRow row = atSave(HEARING_1, Phase.SETTLED_IN);
            when(store.unconfirmed()).thenReturn(List.of(row));
            when(reader.readShare(any())).thenReturn(NOT_SHARED);
            when(reader.readDraft(any())).thenReturn(new ReadOutcome.DraftAnswer(new HearingDraft.Versioned(VERSION_READ)));
            when(store.resendSave(any(), any())).thenReturn(true);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(store, times(1)).resendSave(lease, row);
            verify(store, never()).resume(any(), any(), any());
            assertThat(completed().savesResent()).isEqualTo(1);
        }

        @Test
        @DisplayName("No draft on the day, at the version bulk read: the save is sent once more")
        void no_draft_at_the_version_read_should_resend_the_save() {
            final UnconfirmedRow row = atSave(HEARING_1, Phase.SETTLED_IN);
            when(store.unconfirmed()).thenReturn(List.of(row));
            when(reader.readShare(any())).thenReturn(NOT_SHARED);
            when(reader.readDraft(any())).thenReturn(new ReadOutcome.DraftAnswer(new HearingDraft.None(VERSION_READ)));
            when(store.resendSave(any(), any())).thenReturn(true);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(store, times(1)).resendSave(lease, row);
        }

        @Test
        @DisplayName("Hearing's draft one version on (the save may have landed): never resent, so it cannot be "
                + "saved twice")
        void a_draft_a_version_on_should_not_be_resent() {
            final UnconfirmedRow row = atSave(HEARING_1, Phase.SETTLED_IN);
            when(store.unconfirmed()).thenReturn(List.of(row));
            when(reader.readShare(any())).thenReturn(NOT_SHARED);
            when(reader.readDraft(any())).thenReturn(new ReadOutcome.DraftAnswer(
                    new HearingDraft.Versioned(VERSION_READ + 1)));

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            nothingWritten();
        }

        @Test
        @DisplayName("Back in UNCONFIRMED after its resend (attempt 2, resumed_at set): never resent again and its "
                + "draft not read")
        void a_row_already_resent_should_never_be_resent_again() {
            final UnconfirmedRow row = row(HEARING_1, Step.DRAFT_SENT, 2, List.of(), false, false,
                    Instant.parse("2026-12-01T10:05:01Z"), Phase.SETTLED_IN);
            when(store.unconfirmed()).thenReturn(List.of(row));
            when(reader.readShare(any())).thenReturn(NOT_SHARED);

            assertThat(runner().run(lease)).isEqualTo(RunOutcome.COMPLETED);

            verify(reader, never()).readDraft(any());
            nothingWritten();
        }
    }
}

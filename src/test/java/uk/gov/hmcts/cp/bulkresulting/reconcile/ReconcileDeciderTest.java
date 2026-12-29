package uk.gov.hmcts.cp.bulkresulting.reconcile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;

/**
 * Reconcile's decisions for one row from its reads (006 data-model.md, Settling; FR-012, FR-013), as
 * plain unit tests. Every fixture is synthetic.
 */
@DisplayName("Reconcile's decisions")
class ReconcileDeciderTest {

    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000b01");
    private static final UUID HEARING = UUID.fromString("a0000000-0000-4000-8000-000000000b01");
    private static final UUID OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000b01");
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777b01");
    private static final Instant THEN = Instant.parse("2026-12-23T10:00:00Z");

    @Test
    @DisplayName("A row whose batch template gives no line count is left unchanged, however its day reads")
    void a_row_with_no_template_line_count_should_be_left_unchanged() {
        final UnconfirmedRow row = new UnconfirmedRow(BULK, null, HEARING, 3, Step.SHARE_SENT, 1, 2,
                Set.of(OFFENCE), List.of(), true, null, Park.NONE, null, null, THEN, THEN, SUBMITTER,
                LocalDate.parse("2026-12-01"), null, false, true, true, true);
        final ReadOutcome shared = new ReadOutcome.ShareLines(List.of(new ShareLine(
                UUID.fromString("10000000-0000-4000-8000-000000000b01"), OFFENCE, LocalDate.parse("2026-12-01"),
                SUBMITTER)));

        assertThat(new ReconcileDecider().decide(row, shared)).isEqualTo(new RowDecision.Unchanged());
    }

    /**
     * Settling an UNCONFIRMED row from its share read (data-model.md, Settling (a) to (c) and "otherwise";
     * FR-012, FR-013), over two target offences and a one-line template, before its give-up deadline.
     */
    @Nested
    @DisplayName("Settle (FR-012, FR-013)")
    class Settle {

        private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000c01");
        private static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000c02");
        private static final UUID OUTSIDE = UUID.fromString("f0000000-0000-4000-8000-000000000c03");
        private static final UUID CLERK = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-000000000c01");
        private static final UUID CLERK_LINE_1 = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000c01");
        private static final UUID CLERK_LINE_2 = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000c02");
        private static final LocalDate WINTER = LocalDate.parse("2026-12-01");
        private static final LocalDate WINTER_LATER = LocalDate.parse("2026-12-02");
        private static final LocalDate SUMMER = LocalDate.parse("2026-07-15");
        private static final Instant WINTER_START = Instant.parse("2026-12-01T00:00:00Z");
        private static final Instant SUMMER_START = Instant.parse("2026-07-14T23:00:00Z");
        private static final ReconcileDecider DECIDER = new ReconcileDecider();
        private static final RowDecision UNCHANGED = new RowDecision.Unchanged();

        /** A row with two target offences and a one-line template, before its deadline. */
        private static UnconfirmedRow row(final Park park, final boolean settleDelayPassed) {
            return row(park, settleDelayPassed, 1);
        }

        /** A row with two target offences, at attempt 1, and a template of the line count given, before its deadline. */
        private static UnconfirmedRow row(final Park park, final boolean settleDelayPassed, final int templateLines) {
            return new UnconfirmedRow(BULK, null, HEARING, 4, Step.SHARE_SENT, 1, 2, Set.of(O1, O2), List.of(), true,
                    null, park, null, null, THEN, THEN, SUBMITTER, WINTER, templateLines, false, settleDelayPassed,
                    false, false);
        }

        /** This batch's line for the offence, for the template line given. */
        private static ShareLine own(final UUID offenceId, final int templateLine, final LocalDate sharedDate) {
            return new ShareLine(ResultLineIds.lineId(BULK, HEARING, offenceId, templateLine), offenceId, sharedDate,
                    SUBMITTER);
        }

        private static ShareLine other(final UUID lineId, final UUID offenceId, final LocalDate sharedDate,
                                       final UUID sharer) {
            return new ShareLine(lineId, offenceId, sharedDate, sharer);
        }

        private static ReadOutcome lines(final ShareLine... lines) {
            return new ReadOutcome.ShareLines(List.of(lines));
        }

        /** Some target offence shared, one not. */
        private static ReadOutcome partlyShared() {
            return lines(own(O1, 0, WINTER), other(CLERK_LINE_2, O2, null, null));
        }

        private static ReadOutcome notShared() {
            return lines();
        }

        @Test
        @DisplayName("(a) Shared on every offence with one of this batch's lines: SUCCESS, the submitter, the start "
                + "of its shared day in Europe/London")
        void shared_with_this_batchs_line_should_settle_success_with_the_submitter_and_its_day() {
            final RowDecision decision = DECIDER.decide(row(Park.NONE, true),
                    lines(own(O1, 0, SUMMER), other(CLERK_LINE_2, O2, SUMMER, CLERK)));

            assertThat(decision).isEqualTo(new RowDecision.Settle(ReconcileStatus.SUCCESS, SUBMITTER, SUMMER_START));
        }

        @Test
        @DisplayName("(a) SUCCESS records this batch's latest shared day, not another sharer's later one")
        void success_should_record_this_batchs_own_shared_day() {
            final RowDecision decision = DECIDER.decide(row(Park.NONE, true),
                    lines(own(O1, 0, WINTER), other(CLERK_LINE_2, O2, WINTER_LATER, CLERK)));

            assertThat(decision).isEqualTo(new RowDecision.Settle(ReconcileStatus.SUCCESS, SUBMITTER, WINTER_START));
        }

        @Test
        @DisplayName("(a) A three-line template: this batch's line for its third template line (index 2) is its own, "
                + "so the day settles SUCCESS")
        void a_line_for_the_last_template_line_should_be_this_batchs() {
            final RowDecision decision = DECIDER.decide(row(Park.NONE, true, 3),
                    lines(own(O1, 2, WINTER), other(CLERK_LINE_2, O2, WINTER, CLERK)));

            assertThat(decision).isEqualTo(new RowDecision.Settle(ReconcileStatus.SUCCESS, SUBMITTER, WINTER_START));
        }

        @Test
        @DisplayName("(a) SUCCESS when another sharer's line comes first and this batch's line follows")
        void success_should_be_decided_when_another_sharers_line_comes_first() {
            final RowDecision decision = DECIDER.decide(row(Park.NONE, true),
                    lines(other(CLERK_LINE_1, O1, WINTER_LATER, CLERK), own(O2, 0, WINTER)));

            assertThat(decision).isEqualTo(new RowDecision.Settle(ReconcileStatus.SUCCESS, SUBMITTER, WINTER_START));
        }

        @Test
        @DisplayName("(a) SUCCESS is decided before the settle delay too")
        void success_should_be_decided_before_the_settle_delay() {
            final RowDecision decision = DECIDER.decide(row(Park.NONE, false),
                    lines(own(O1, 0, WINTER), own(O2, 0, WINTER)));

            assertThat(decision).isEqualTo(new RowDecision.Settle(ReconcileStatus.SUCCESS, SUBMITTER, WINTER_START));
        }

        @Test
        @DisplayName("(a) SUCCESS from either park")
        void success_should_settle_either_park() {
            final ReadOutcome shared = lines(own(O1, 0, WINTER), own(O2, 0, WINTER));
            final RowDecision success = new RowDecision.Settle(ReconcileStatus.SUCCESS, SUBMITTER, WINTER_START);

            assertThat(DECIDER.decide(row(Park.CONFLICT_PENDING, false), shared)).isEqualTo(success);
            assertThat(DECIDER.decide(row(Park.ALL_TARGETS_SHARED_PENDING, false), shared)).isEqualTo(success);
        }

        @Test
        @DisplayName("(b) Shared on every offence, none of the lines this batch's: SHARED_ELSEWHERE, the first "
                + "shared line's sharer and the start of the latest shared day")
        void shared_by_others_should_settle_shared_elsewhere_with_the_sharer_and_day() {
            final RowDecision decision = DECIDER.decide(row(Park.NONE, true),
                    lines(other(CLERK_LINE_1, O1, WINTER, CLERK), other(CLERK_LINE_2, O2, WINTER_LATER, null)));

            assertThat(decision).isEqualTo(new RowDecision.Settle(ReconcileStatus.SHARED_ELSEWHERE, CLERK,
                    Instant.parse("2026-12-02T00:00:00Z")));
        }

        @Test
        @DisplayName("(b) SHARED_ELSEWHERE with no sharer given records none, before the settle delay too")
        void shared_elsewhere_without_a_sharer_should_record_none() {
            final RowDecision decision = DECIDER.decide(row(Park.ALL_TARGETS_SHARED_PENDING, false),
                    lines(other(CLERK_LINE_1, O1, SUMMER, null), other(CLERK_LINE_2, O2, SUMMER, CLERK)));

            assertThat(decision).isEqualTo(new RowDecision.Settle(ReconcileStatus.SHARED_ELSEWHERE, null,
                    SUMMER_START));
        }

        @Test
        @DisplayName("A line id of this batch's form for a template line beyond the template's count is not this "
                + "batch's")
        void a_line_beyond_the_template_should_not_be_this_batchs() {
            final RowDecision decision = DECIDER.decide(row(Park.NONE, true),
                    lines(other(CLERK_LINE_2, O2, WINTER, CLERK), own(O1, 1, WINTER)));

            assertThat(decision).isEqualTo(new RowDecision.Settle(ReconcileStatus.SHARED_ELSEWHERE, CLERK,
                    WINTER_START));
        }

        @Test
        @DisplayName("A shared line for an offence outside the targets counts for neither side")
        void a_shared_line_outside_the_targets_should_be_ignored() {
            final ReadOutcome outsideOwn = lines(other(CLERK_LINE_1, O1, WINTER, CLERK),
                    other(CLERK_LINE_2, O2, WINTER, CLERK), own(OUTSIDE, 0, WINTER_LATER));

            assertThat(DECIDER.decide(row(Park.NONE, true), outsideOwn)).as("not this batch's, not its day")
                    .isEqualTo(new RowDecision.Settle(ReconcileStatus.SHARED_ELSEWHERE, CLERK, WINTER_START));
            assertThat(DECIDER.decide(row(Park.CONFLICT_PENDING, false), lines(own(OUTSIDE, 0, WINTER))))
                    .as("no target shared: not settled before the delay").isEqualTo(UNCHANGED);
        }

        @Test
        @DisplayName("(c) CONFLICT_PENDING, the day not shared or partly shared: CONFLICT once the settle delay "
                + "has passed")
        void conflict_pending_not_shared_should_settle_conflict_after_the_delay() {
            assertThat(DECIDER.decide(row(Park.CONFLICT_PENDING, true), notShared())).as("empty line list")
                    .isEqualTo(new RowDecision.Conflict());
            assertThat(DECIDER.decide(row(Park.CONFLICT_PENDING, true),
                    lines(other(CLERK_LINE_1, O1, null, CLERK), other(CLERK_LINE_2, O2, null, CLERK))))
                    .as("lines, none shared").isEqualTo(new RowDecision.Conflict());
            assertThat(DECIDER.decide(row(Park.CONFLICT_PENDING, true), partlyShared())).as("partly shared")
                    .isEqualTo(new RowDecision.Conflict());
        }

        @Test
        @DisplayName("(c) CONFLICT_PENDING before the settle delay: unchanged")
        void conflict_pending_before_the_delay_should_be_unchanged() {
            assertThat(DECIDER.decide(row(Park.CONFLICT_PENDING, false), notShared())).isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(row(Park.CONFLICT_PENDING, false), partlyShared())).isEqualTo(UNCHANGED);
        }

        @Test
        @DisplayName("ALL_TARGETS_SHARED_PENDING, the day partly or not shared: unchanged, never CONFLICT")
        void all_targets_shared_pending_not_shared_should_be_unchanged() {
            assertThat(DECIDER.decide(row(Park.ALL_TARGETS_SHARED_PENDING, true), partlyShared())).isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(row(Park.ALL_TARGETS_SHARED_PENDING, true), notShared())).isEqualTo(UNCHANGED);
        }

        @Test
        @DisplayName("Not parked, the day partly or not shared, before its deadline: unchanged")
        void unparked_not_shared_should_be_unchanged_before_the_deadline() {
            assertThat(DECIDER.decide(row(Park.NONE, true), partlyShared())).isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(row(Park.NONE, true), notShared())).isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(row(Park.NONE, false), partlyShared())).isEqualTo(UNCHANGED);
        }

        @Test
        @DisplayName("A refused read: NOT_ELIGIBLE (NOT_PERMITTED), not parked or parked CONFLICT_PENDING, before "
                + "the settle delay too")
        void a_refused_read_should_make_the_row_not_eligible() {
            final RowDecision notEligible = new RowDecision.NotEligible(ReconcileFailureCode.NOT_PERMITTED);

            assertThat(DECIDER.decide(row(Park.NONE, true), new ReadOutcome.Refused(403))).isEqualTo(notEligible);
            assertThat(DECIDER.decide(row(Park.NONE, false), new ReadOutcome.Refused(401))).isEqualTo(notEligible);
            assertThat(DECIDER.decide(row(Park.CONFLICT_PENDING, true), new ReadOutcome.Refused(403)))
                    .isEqualTo(notEligible);
        }

        @Test
        @DisplayName("A refused read on ALL_TARGETS_SHARED_PENDING is a failed read: unchanged")
        void a_refused_read_on_all_targets_shared_pending_should_be_unchanged() {
            assertThat(DECIDER.decide(row(Park.ALL_TARGETS_SHARED_PENDING, true), new ReadOutcome.Refused(403)))
                    .isEqualTo(UNCHANGED);
        }

        @Test
        @DisplayName("A failed read is never \"not shared\": unchanged before the deadline, whatever the park")
        void a_failed_read_should_leave_the_row_unchanged() {
            final ReadOutcome failed = new ReadOutcome.Failed("status=503");

            assertThat(DECIDER.decide(row(Park.NONE, true), failed)).isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(row(Park.CONFLICT_PENDING, true), failed)).isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(row(Park.ALL_TARGETS_SHARED_PENDING, true), failed)).isEqualTo(UNCHANGED);
        }

        @Test
        @DisplayName("A draft answer is no share read: refused")
        void a_draft_answer_should_be_refused_as_a_share_read() {
            final ReadOutcome draft = new ReadOutcome.DraftAnswer(new HearingDraft.Versioned(3));

            assertThatThrownBy(() -> DECIDER.decide(row(Park.NONE, true), draft))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A draft answer is not a share read");
        }
    }

    /**
     * A row past its give-up deadline {@code D} (the store's {@link UnconfirmedRow#deadlinePassed()}, which
     * includes the settle delay after the last UNCONFIRMED; FR-018a) that no earlier rule settles
     * (data-model.md, Settling (e) and Give-up; FR-019), over two target offences and a one-line template.
     * The deadline is the store's flag, computed on the database clock: the timing cases (one second before
     * {@code D}, a 10-minute budget given up at 11 minutes) are {@code ReconcileGiveUpIT}'s.
     */
    @Nested
    @DisplayName("GiveUp (FR-019)")
    class GiveUp {

        private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000d01");
        private static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000d02");
        private static final UUID CLERK = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-000000000d01");
        private static final UUID CLERK_LINE = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000d01");
        private static final LocalDate DAY = LocalDate.parse("2026-12-01");
        private static final Instant DAY_START = Instant.parse("2026-12-01T00:00:00Z");
        private static final ReconcileDecider DECIDER = new ReconcileDecider();
        private static final RowDecision UNCHANGED = new RowDecision.Unchanged();
        private static final RowDecision VERIFIED = new RowDecision.GiveUp(ReconcileStatus.NOT_SHARED,
                ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.VERIFIED);
        private static final RowDecision UNVERIFIED = new RowDecision.GiveUp(ReconcileStatus.NOT_SHARED,
                ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.UNVERIFIED);
        private static final RowDecision UNATTRIBUTED = new RowDecision.GiveUp(ReconcileStatus.SHARED_ELSEWHERE,
                ReconcileFailureCode.UNATTRIBUTED, null);
        private static final ReadOutcome FAILED = new ReadOutcome.Failed("status=503");

        /** A row with two target offences, its settle delay and budget passed, and its deadline as given. */
        private static UnconfirmedRow row(final Park park, final boolean deadlinePassed) {
            return new UnconfirmedRow(BULK, null, HEARING, 6, Step.SHARE_SENT, 1, 2, Set.of(O1, O2), List.of(), true,
                    null, park, null, null, THEN, THEN, SUBMITTER, DAY, 1, false, true, true, deadlinePassed);
        }

        private static ShareLine own(final UUID offenceId) {
            return new ShareLine(ResultLineIds.lineId(BULK, HEARING, offenceId, 0), offenceId, DAY, SUBMITTER);
        }

        private static ReadOutcome lines(final ShareLine... lines) {
            return new ReadOutcome.ShareLines(List.of(lines));
        }

        private static ReadOutcome partlyShared() {
            return lines(own(O1));
        }

        @Test
        @DisplayName("Not parked, the day not shared, past D: NOT_SHARED (OUTCOME_NOT_CONFIRMED), verified")
        void not_shared_past_the_deadline_should_give_up_verified() {
            assertThat(DECIDER.decide(row(Park.NONE, true), lines())).as("empty line list").isEqualTo(VERIFIED);
            assertThat(DECIDER.decide(row(Park.NONE, true), lines(new ShareLine(CLERK_LINE, O1, null, null))))
                    .as("a line, not shared").isEqualTo(VERIFIED);
        }

        @Test
        @DisplayName("Not parked, the day partly shared, past D: NOT_SHARED, unverified")
        void partly_shared_past_the_deadline_should_give_up_unverified() {
            assertThat(DECIDER.decide(row(Park.NONE, true), partlyShared())).isEqualTo(UNVERIFIED);
        }

        @Test
        @DisplayName("A failed read past D: NOT_SHARED, unverified, not parked or parked CONFLICT_PENDING")
        void a_failed_read_past_the_deadline_should_give_up_unverified() {
            assertThat(DECIDER.decide(row(Park.NONE, true), FAILED)).as("not parked").isEqualTo(UNVERIFIED);
            assertThat(DECIDER.decide(row(Park.CONFLICT_PENDING, true), FAILED)).as("CONFLICT_PENDING")
                    .isEqualTo(UNVERIFIED);
        }

        @Test
        @DisplayName("CONFLICT_PENDING read not or partly shared past D: CONFLICT, (c) before (e)")
        void conflict_pending_past_the_deadline_should_still_settle_conflict() {
            assertThat(DECIDER.decide(row(Park.CONFLICT_PENDING, true), lines())).isEqualTo(new RowDecision.Conflict());
            assertThat(DECIDER.decide(row(Park.CONFLICT_PENDING, true), partlyShared()))
                    .isEqualTo(new RowDecision.Conflict());
        }

        @Test
        @DisplayName("ALL_TARGETS_SHARED_PENDING past D, not shared, partly shared, failed or refused: SHARED_ELSEWHERE "
                + "(UNATTRIBUTED), no check")
        void all_targets_shared_pending_past_the_deadline_should_give_up_unattributed() {
            final UnconfirmedRow parked = row(Park.ALL_TARGETS_SHARED_PENDING, true);

            assertThat(DECIDER.decide(parked, lines())).as("not shared").isEqualTo(UNATTRIBUTED);
            assertThat(DECIDER.decide(parked, partlyShared())).as("partly shared").isEqualTo(UNATTRIBUTED);
            assertThat(DECIDER.decide(parked, FAILED)).as("failed").isEqualTo(UNATTRIBUTED);
            assertThat(DECIDER.decide(parked, new ReadOutcome.Refused(403))).as("refused").isEqualTo(UNATTRIBUTED);
        }

        @Test
        @DisplayName("Past D, the day shared: settled by (a) or (b), never given up")
        void shared_past_the_deadline_should_settle_not_give_up() {
            assertThat(DECIDER.decide(row(Park.NONE, true), lines(own(O1), own(O2))))
                    .isEqualTo(new RowDecision.Settle(ReconcileStatus.SUCCESS, SUBMITTER, DAY_START));
            assertThat(DECIDER.decide(row(Park.ALL_TARGETS_SHARED_PENDING, true),
                    lines(new ShareLine(CLERK_LINE, O1, DAY, CLERK), new ShareLine(CLERK_LINE, O2, DAY, CLERK))))
                    .isEqualTo(new RowDecision.Settle(ReconcileStatus.SHARED_ELSEWHERE, CLERK, DAY_START));
        }

        @Test
        @DisplayName("A refused read past D on a row not parked ALL_TARGETS_SHARED_PENDING: NOT_ELIGIBLE, not given up")
        void a_refused_read_past_the_deadline_should_make_the_row_not_eligible() {
            final RowDecision notEligible = new RowDecision.NotEligible(ReconcileFailureCode.NOT_PERMITTED);

            assertThat(DECIDER.decide(row(Park.NONE, true), new ReadOutcome.Refused(401))).isEqualTo(notEligible);
            assertThat(DECIDER.decide(row(Park.CONFLICT_PENDING, true), new ReadOutcome.Refused(403)))
                    .isEqualTo(notEligible);
        }

        @Test
        @DisplayName("Before D (one second before it, the flag false): unchanged, whatever the read and park")
        void before_the_deadline_should_be_unchanged() {
            assertThat(DECIDER.decide(row(Park.NONE, false), lines())).as("not shared").isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(row(Park.NONE, false), partlyShared())).as("partly").isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(row(Park.NONE, false), FAILED)).as("failed").isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(row(Park.CONFLICT_PENDING, false), FAILED)).as("conflict pending, failed")
                    .isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(row(Park.ALL_TARGETS_SHARED_PENDING, false), lines())).as("parked, not shared")
                    .isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(row(Park.ALL_TARGETS_SHARED_PENDING, false), new ReadOutcome.Refused(403)))
                    .as("parked, refused").isEqualTo(UNCHANGED);
        }

        @Test
        @DisplayName("A row whose batch template gives no line count is never given up")
        void a_row_with_no_template_line_count_should_never_be_given_up() {
            final UnconfirmedRow row = new UnconfirmedRow(BULK, null, HEARING, 6, Step.SHARE_SENT, 1, 2, Set.of(O1, O2),
                    List.of(), true, null, Park.NONE, null, null, THEN, THEN, SUBMITTER, DAY, null, false, true, true,
                    true);

            assertThat(DECIDER.decide(row, lines())).isEqualTo(UNCHANGED);
        }
    }

    /**
     * A check of an unverified NOT_SHARED give-up (data-model.md, Give-up check states; FR-021a), over two
     * target offences and a one-line template.
     */
    @Nested
    @DisplayName("GiveUpCheck (FR-021a)")
    class Checks {

        private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000e01");
        private static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000e02");
        private static final UUID CLERK = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-000000000e01");
        private static final UUID CLERK_LINE = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000e01");
        private static final LocalDate DAY = LocalDate.parse("2026-07-15");
        private static final LocalDate LATER = LocalDate.parse("2026-07-16");
        private static final Instant LATER_START = Instant.parse("2026-07-15T23:00:00Z");
        private static final ReconcileDecider DECIDER = new ReconcileDecider();
        private static final RowDecision VERIFIED = new RowDecision.CheckOutcome(GiveUpCheck.VERIFIED, null, null);
        private static final RowDecision CHECKED_ONLY = new RowDecision.CheckOutcome(null, null, null);

        private static GiveUpCheckRow check(final Integer templateLineCount) {
            return new GiveUpCheckRow(BULK, null, HEARING, 7, Step.SHARE_SENT, 1, Set.of(O1, O2), null, null, THEN, THEN,
                    SUBMITTER, DAY, templateLineCount, false);
        }

        private static ShareLine own(final UUID offenceId, final LocalDate sharedDate) {
            return new ShareLine(ResultLineIds.lineId(BULK, HEARING, offenceId, 0), offenceId, sharedDate, SUBMITTER);
        }

        private static ShareLine clerks(final UUID offenceId) {
            return new ShareLine(CLERK_LINE, offenceId, DAY, CLERK);
        }

        private static ReadOutcome lines(final ShareLine... lines) {
            return new ReadOutcome.ShareLines(List.of(lines));
        }

        @Test
        @DisplayName("Not shared: VERIFIED, no sharer")
        void not_shared_should_verify() {
            assertThat(DECIDER.check(check(1), lines())).isEqualTo(VERIFIED);
        }

        @Test
        @DisplayName("Shared, none of the lines this batch's: VERIFIED, the row stays NOT_SHARED")
        void shared_by_others_only_should_verify() {
            assertThat(DECIDER.check(check(1), lines(clerks(O1), clerks(O2)))).isEqualTo(VERIFIED);
        }

        @Test
        @DisplayName("Shared with this batch's lines: CORRECTED, the submitter and the start of this batch's latest "
                + "shared day in Europe/London")
        void shared_with_this_batchs_lines_should_correct() {
            assertThat(DECIDER.check(check(1), lines(own(O1, DAY), own(O2, LATER))))
                    .isEqualTo(new RowDecision.CheckOutcome(GiveUpCheck.CORRECTED, SUBMITTER, LATER_START));
        }

        @Test
        @DisplayName("Partly shared, a failed read or a refused one: only the check time recorded")
        void partly_shared_failed_or_refused_should_record_the_check_only() {
            assertThat(DECIDER.check(check(1), lines(own(O1, DAY)))).as("partly").isEqualTo(CHECKED_ONLY);
            assertThat(DECIDER.check(check(1), new ReadOutcome.Failed("failure=timeout"))).as("failed")
                    .isEqualTo(CHECKED_ONLY);
            assertThat(DECIDER.check(check(1), new ReadOutcome.Refused(401))).as("refused").isEqualTo(CHECKED_ONLY);
        }

        @Test
        @DisplayName("A give-up whose batch template gives no line count: only the check time recorded")
        void a_check_with_no_template_line_count_should_record_the_check_only() {
            assertThat(DECIDER.check(check(null), lines(own(O1, DAY), own(O2, DAY)))).isEqualTo(CHECKED_ONLY);
        }

        @Test
        @DisplayName("A draft answer is no share read: refused")
        void a_draft_answer_should_be_refused_as_a_check_read() {
            final ReadOutcome draft = new ReadOutcome.DraftAnswer(new HearingDraft.Versioned(3));

            assertThatThrownBy(() -> DECIDER.check(check(1), draft)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A draft answer is not a share read");
        }
    }

    /**
     * The draft read and the resume of a candidate stopped past its save (data-model.md, When each read is made,
     * Resume; FR-011, FR-016, FR-017, FR-018; US4 scenarios 1, 2, 3, 7 to 9), over two target offences and a
     * one-line template, the version read 3.
     */
    @Nested
    @DisplayName("Resume (FR-016, FR-017, FR-018)")
    class Resume {

        private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000e01");
        private static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000e02");
        private static final UUID D1 = UUID.fromString("d0000000-0000-4000-8000-000000000e01");
        private static final UUID D2 = UUID.fromString("d0000000-0000-4000-8000-000000000e02");
        private static final UUID CLERK = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-000000000e01");
        private static final UUID CLERK_LINE = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000e01");
        private static final LocalDate DAY = LocalDate.parse("2026-12-01");
        private static final int READ = 3;
        private static final ReconcileDecider DECIDER = new ReconcileDecider();
        private static final RowDecision UNCHANGED = new RowDecision.Unchanged();
        private static final ReadOutcome NOT_SHARED = new ReadOutcome.ShareLines(List.of());
        private static final ReadOutcome OURS_AT_NEXT = draft(new HearingDraft.Versioned(READ + 1));

        /** A candidate stopped past its save: not parked, never resumed, delay passed, budget left, owned. */
        private static Candidate candidate(final Step step, final List<UUID> confirmed) {
            return new Candidate(step, confirmed, Park.NONE, null, true, false, true, READ, 1);
        }

        private static ReadOutcome draft(final HearingDraft draft) {
            return new ReadOutcome.DraftAnswer(draft);
        }

        private static ShareLine own(final UUID offenceId) {
            return new ShareLine(ResultLineIds.lineId(BULK, HEARING, offenceId, 0), offenceId, DAY, SUBMITTER);
        }

        @Test
        @DisplayName("A candidate stopped past its save whose day reads not shared has its draft read")
        void a_candidate_past_its_save_not_shared_should_have_its_draft_read() {
            assertThat(DECIDER.needsDraft(candidate(Step.ATTENDANCE_SENT, List.of(D1)).row(), NOT_SHARED))
                    .as("at attendance").isTrue();
            assertThat(DECIDER.needsDraft(candidate(Step.SHARE_SENT, List.of(D1, D2)).row(), NOT_SHARED))
                    .as("at its share").isTrue();
            assertThat(DECIDER.needsDraft(candidate(Step.DRAFT_SAVED, List.of()).row(), NOT_SHARED))
                    .as("at its saved draft").isTrue();
        }

        @Test
        @DisplayName("No draft read after a share read that is shared, partly shared, failed or refused")
        void no_draft_read_unless_the_share_read_showed_not_shared() {
            final UnconfirmedRow row = candidate(Step.ATTENDANCE_SENT, List.of(D1)).row();

            assertThat(DECIDER.needsDraft(row, new ReadOutcome.ShareLines(List.of(own(O1), own(O2)))))
                    .as("shared").isFalse();
            assertThat(DECIDER.needsDraft(row, new ReadOutcome.ShareLines(List.of(own(O1))))).as("partly shared")
                    .isFalse();
            assertThat(DECIDER.needsDraft(row, new ReadOutcome.ShareLines(List.of(
                    new ShareLine(CLERK_LINE, O1, DAY, CLERK))))).as("partly shared by another").isFalse();
            assertThat(DECIDER.needsDraft(row, new ReadOutcome.Failed("status=503"))).as("failed").isFalse();
            assertThat(DECIDER.needsDraft(row, new ReadOutcome.Refused(403))).as("refused").isFalse();
        }

        @Test
        @DisplayName("No draft read for a row that is no candidate: parked, resumed, in its settle delay, its budget "
                + "ended, no ownership record, no version read or no template line count")
        void no_draft_read_for_a_row_that_is_no_candidate() {
            final Candidate base = candidate(Step.ATTENDANCE_SENT, List.of(D1));

            assertThat(DECIDER.needsDraft(base.park(Park.CONFLICT_PENDING).row(), NOT_SHARED)).as("CONFLICT_PENDING")
                    .isFalse();
            assertThat(DECIDER.needsDraft(base.park(Park.ALL_TARGETS_SHARED_PENDING).row(), NOT_SHARED))
                    .as("ALL_TARGETS_SHARED_PENDING").isFalse();
            assertThat(DECIDER.needsDraft(base.resumed(THEN).row(), NOT_SHARED)).as("resumed once").isFalse();
            assertThat(DECIDER.needsDraft(base.delayPassed(false).row(), NOT_SHARED)).as("in its settle delay")
                    .isFalse();
            assertThat(DECIDER.needsDraft(base.budgetEnded(true).row(), NOT_SHARED)).as("budget ended").isFalse();
            assertThat(DECIDER.needsDraft(base.owned(false).row(), NOT_SHARED)).as("no ownership record").isFalse();
            assertThat(DECIDER.needsDraft(base.versionRead(null).row(), NOT_SHARED)).as("no version read").isFalse();
            assertThat(DECIDER.needsDraft(base.templateLines(null).row(), NOT_SHARED)).as("no template line count")
                    .isFalse();
        }

        @Test
        @DisplayName("A row stopped at its read, before any save, is no candidate: no draft read, left unchanged")
        void a_row_stopped_at_its_read_should_be_no_candidate() {
            final UnconfirmedRow row = candidate(Step.READ, List.of()).row();

            assertThat(DECIDER.needsDraft(row, NOT_SHARED)).as("no draft read").isFalse();
            assertThat(DECIDER.decide(row, NOT_SHARED, OURS_AT_NEXT)).as("unchanged").isEqualTo(UNCHANGED);
        }

        @Test
        @DisplayName("Sc 2: stopped at attendance for its second defendant, the first confirmed: resumed at "
                + "ATTENDANCE_SENT with no defendant awaited")
        void a_row_with_a_confirmed_defendant_should_resume_at_attendance() {
            assertThat(DECIDER.decide(candidate(Step.ATTENDANCE_SENT, List.of(D1)).row(), NOT_SHARED, OURS_AT_NEXT))
                    .isEqualTo(new RowDecision.Resume(Step.ATTENDANCE_SENT));
        }

        @Test
        @DisplayName("Sc 3: stopped at its share, every defendant confirmed: resumed at ATTENDANCE_SENT, so only the "
                + "share is sent")
        void a_row_stopped_at_its_share_should_resume_at_attendance() {
            assertThat(DECIDER.decide(candidate(Step.SHARE_SENT, List.of(D1, D2)).row(), NOT_SHARED, OURS_AT_NEXT))
                    .isEqualTo(new RowDecision.Resume(Step.ATTENDANCE_SENT));
        }

        @Test
        @DisplayName("Stopped at attendance for its first defendant, none confirmed: resumed at DRAFT_SAVED")
        void a_row_with_no_confirmed_defendant_should_resume_at_the_saved_draft() {
            assertThat(DECIDER.decide(candidate(Step.ATTENDANCE_SENT, List.of()).row(), NOT_SHARED, OURS_AT_NEXT))
                    .isEqualTo(new RowDecision.Resume(Step.DRAFT_SAVED));
        }

        @Test
        @DisplayName("Sc 8: no draft, a draft at another version or not bulk's, or no ownership record: not resumed")
        void a_draft_that_is_not_this_batchs_at_the_version_written_should_not_resume() {
            final UnconfirmedRow row = candidate(Step.ATTENDANCE_SENT, List.of(D1)).row();

            assertThat(DECIDER.decide(row, NOT_SHARED, draft(new HearingDraft.None(READ + 1)))).as("no draft")
                    .isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(row, NOT_SHARED, draft(new HearingDraft.Versioned(READ + 2))))
                    .as("a later version").isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(row, NOT_SHARED, draft(new HearingDraft.Versioned(READ))))
                    .as("the version read").isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(row, NOT_SHARED, draft(new HearingDraft.NotBulks()))).as("not bulk's")
                    .isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(candidate(Step.ATTENDANCE_SENT, List.of(D1)).owned(false).row(), NOT_SHARED,
                    OURS_AT_NEXT)).as("no ownership record").isEqualTo(UNCHANGED);
        }

        @Test
        @DisplayName("Sc 7 and 9: resumed once already, parked, or its budget ended: never resumed")
        void a_row_resumed_parked_or_out_of_budget_should_never_resume() {
            final Candidate base = candidate(Step.ATTENDANCE_SENT, List.of(D1));

            assertThat(DECIDER.decide(base.resumed(THEN).row(), NOT_SHARED, OURS_AT_NEXT)).as("resumed once")
                    .isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(base.park(Park.CONFLICT_PENDING).row(), NOT_SHARED, OURS_AT_NEXT))
                    .as("CONFLICT_PENDING, in its settle delay").isNotInstanceOf(RowDecision.Resume.class);
            assertThat(DECIDER.decide(base.park(Park.ALL_TARGETS_SHARED_PENDING).row(), NOT_SHARED, OURS_AT_NEXT))
                    .as("ALL_TARGETS_SHARED_PENDING").isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(base.budgetEnded(true).row(), NOT_SHARED, OURS_AT_NEXT)).as("budget ended")
                    .isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(base.delayPassed(false).row(), NOT_SHARED, OURS_AT_NEXT))
                    .as("in its settle delay").isEqualTo(UNCHANGED);
        }

        @Test
        @DisplayName("Sc 8: a partly shared day never resumes a row, whatever its draft")
        void a_partly_shared_day_should_never_resume() {
            assertThat(DECIDER.decide(candidate(Step.ATTENDANCE_SENT, List.of(D1)).row(),
                    new ReadOutcome.ShareLines(List.of(own(O1))), OURS_AT_NEXT)).isEqualTo(UNCHANGED);
        }

        @Test
        @DisplayName("A shared day settles as the share read alone decides it, whatever the draft")
        void a_shared_day_should_settle_from_the_share_read() {
            final UnconfirmedRow row = candidate(Step.ATTENDANCE_SENT, List.of(D1)).row();
            final ReadOutcome shared = new ReadOutcome.ShareLines(List.of(own(O1), own(O2)));

            assertThat(DECIDER.decide(row, shared, OURS_AT_NEXT)).isEqualTo(DECIDER.decide(row, shared))
                    .isInstanceOf(RowDecision.Settle.class);
        }

        @Test
        @DisplayName("A refused draft read: NOT_ELIGIBLE (NOT_PERMITTED); a failed one leaves the row unchanged")
        void a_refused_draft_read_should_be_not_eligible_and_a_failed_one_unchanged() {
            final UnconfirmedRow row = candidate(Step.ATTENDANCE_SENT, List.of(D1)).row();

            assertThat(DECIDER.decide(row, NOT_SHARED, new ReadOutcome.Refused(401)))
                    .isEqualTo(new RowDecision.NotEligible(ReconcileFailureCode.NOT_PERMITTED));
            assertThat(DECIDER.decide(row, NOT_SHARED, new ReadOutcome.Failed("failure=timeout"))).isEqualTo(UNCHANGED);
        }

        @Test
        @DisplayName("A share answer is no draft read: refused")
        void a_share_answer_should_be_refused_as_a_draft_read() {
            final UnconfirmedRow row = candidate(Step.ATTENDANCE_SENT, List.of(D1)).row();

            assertThatThrownBy(() -> DECIDER.decide(row, NOT_SHARED, NOT_SHARED))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("A share answer is not a draft read");
        }
    }

    /**
     * The draft read and the save resend of a candidate stopped at its save (data-model.md, When each read is made,
     * Save resend; FR-011, FR-016, FR-017a, FR-020; US4 scenarios 4, 5, 7 to 9), over two target offences and a
     * one-line template, the version read 3.
     */
    @Nested
    @DisplayName("SaveResend (FR-017a)")
    class SaveResend {

        /** One of the two target offences the candidate read. */
        private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000e01");
        private static final LocalDate DAY = LocalDate.parse("2026-12-01");
        private static final int READ = 3;
        private static final ReconcileDecider DECIDER = new ReconcileDecider();
        private static final RowDecision UNCHANGED = new RowDecision.Unchanged();
        private static final RowDecision RESEND = new RowDecision.SaveResend();
        private static final ReadOutcome NOT_SHARED = new ReadOutcome.ShareLines(List.of());

        /** A candidate stopped at its save: not parked, never resumed, delay passed, budget left, no record. */
        private static Candidate candidate() {
            return new Candidate(Step.DRAFT_SENT, List.of(), Park.NONE, null, true, false, false, READ, 1);
        }

        private static ReadOutcome draft(final HearingDraft draft) {
            return new ReadOutcome.DraftAnswer(draft);
        }

        @Test
        @DisplayName("A candidate stopped at its save, with no ownership record, has its draft read when its day reads "
                + "not shared, and not when partly shared")
        void a_candidate_at_its_save_should_have_its_draft_read_only_when_not_shared() {
            assertThat(DECIDER.needsDraft(candidate().row(), NOT_SHARED)).as("not shared").isTrue();
            assertThat(DECIDER.needsDraft(candidate().row(), new ReadOutcome.ShareLines(List.of(new ShareLine(
                    ResultLineIds.lineId(BULK, HEARING, O1, 0), O1, DAY, SUBMITTER))))).as("partly shared").isFalse();
        }

        @Test
        @DisplayName("No draft read at the save for a row that is no candidate: parked, resumed, in its settle delay or "
                + "its budget ended")
        void no_draft_read_at_the_save_for_a_row_that_is_no_candidate() {
            assertThat(DECIDER.needsDraft(candidate().park(Park.CONFLICT_PENDING).row(), NOT_SHARED)).as("parked")
                    .isFalse();
            assertThat(DECIDER.needsDraft(candidate().resumed(THEN).row(), NOT_SHARED)).as("resumed").isFalse();
            assertThat(DECIDER.needsDraft(candidate().delayPassed(false).row(), NOT_SHARED)).as("settle delay")
                    .isFalse();
            assertThat(DECIDER.needsDraft(candidate().budgetEnded(true).row(), NOT_SHARED)).as("budget").isFalse();
        }

        @Test
        @DisplayName("Sc 4: hearing's draft still at the version read (a draft, or none at that version): save resend")
        void a_draft_still_at_the_version_read_should_resend_the_save() {
            assertThat(DECIDER.decide(candidate().row(), NOT_SHARED, draft(new HearingDraft.Versioned(READ))))
                    .as("a draft at the version read").isEqualTo(RESEND);
            assertThat(DECIDER.decide(candidate().row(), NOT_SHARED, draft(new HearingDraft.None(READ))))
                    .as("no draft, the day's version the version read").isEqualTo(RESEND);
        }

        @Test
        @DisplayName("Sc 4: the targets answer (version 0) with the version read 0: save resend")
        void the_targets_answer_with_version_read_zero_should_resend_the_save() {
            assertThat(DECIDER.decide(candidate().versionRead(0).row(), NOT_SHARED, draft(new HearingDraft.None(0))))
                    .isEqualTo(RESEND);
        }

        @Test
        @DisplayName("Sc 5: a draft at the version read plus one with no confirmation: not resumed (given up at D)")
        void a_draft_at_the_next_version_should_not_resend_the_save() {
            assertThat(DECIDER.decide(candidate().row(), NOT_SHARED, draft(new HearingDraft.Versioned(READ + 1))))
                    .isEqualTo(UNCHANGED);
        }

        @Test
        @DisplayName("Sc 8: another writer's draft, or a draft at neither the version read nor the next: not resumed")
        void another_writers_draft_or_another_version_should_not_resend_the_save() {
            assertThat(DECIDER.decide(candidate().row(), NOT_SHARED, draft(new HearingDraft.NotBulks())))
                    .as("another writer's").isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(candidate().row(), NOT_SHARED, draft(new HearingDraft.Versioned(READ + 2))))
                    .as("a later version").isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(candidate().row(), NOT_SHARED, draft(new HearingDraft.None(READ + 1))))
                    .as("no draft at the next version").isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(candidate().row(), NOT_SHARED, draft(new HearingDraft.Versioned(READ - 1))))
                    .as("an earlier version").isEqualTo(UNCHANGED);
        }

        @Test
        @DisplayName("Sc 7 and 9: resumed once already, parked, in its settle delay or its budget ended: never resent")
        void a_row_resumed_parked_or_out_of_budget_should_never_resend() {
            final ReadOutcome atRead = draft(new HearingDraft.Versioned(READ));

            assertThat(DECIDER.decide(candidate().resumed(THEN).row(), NOT_SHARED, atRead)).as("resumed")
                    .isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(candidate().park(Park.ALL_TARGETS_SHARED_PENDING).row(), NOT_SHARED, atRead))
                    .as("parked").isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(candidate().budgetEnded(true).row(), NOT_SHARED, atRead)).as("budget")
                    .isEqualTo(UNCHANGED);
            assertThat(DECIDER.decide(candidate().delayPassed(false).row(), NOT_SHARED, atRead)).as("settle delay")
                    .isEqualTo(UNCHANGED);
        }
    }

    /**
     * A row for the resume groups, each value changed by a copy.
     *
     * @param step          the step the row stopped at
     * @param confirmed     the confirmed defendants
     * @param park          the park
     * @param resumedAt     when resumed, or null
     * @param delayPassed   the settle-delay flag
     * @param budgetEnded   the budget flag
     * @param owned         the ownership flag
     * @param versionRead   the version read, or null
     * @param templateLines the template line count, or null
     */
    private record Candidate(Step step, List<UUID> confirmed, Park park, Instant resumedAt, boolean delayPassed,
                             boolean budgetEnded, boolean owned, Integer versionRead, Integer templateLines) {

        private static final Set<UUID> TARGETS = Set.of(UUID.fromString("f0000000-0000-4000-8000-000000000e01"),
                UUID.fromString("f0000000-0000-4000-8000-000000000e02"));

        private UnconfirmedRow row() {
            return new UnconfirmedRow(BULK, null, HEARING, 5, step, 1, versionRead, TARGETS, confirmed,
                    step == Step.SHARE_SENT, null, park, null, resumedAt, THEN, THEN, SUBMITTER,
                    LocalDate.parse("2026-12-01"), templateLines, owned, delayPassed, budgetEnded, false);
        }

        private Candidate park(final Park value) {
            return new Candidate(step, confirmed, value, resumedAt, delayPassed, budgetEnded, owned, versionRead,
                    templateLines);
        }

        private Candidate resumed(final Instant value) {
            return new Candidate(step, confirmed, park, value, delayPassed, budgetEnded, owned, versionRead,
                    templateLines);
        }

        private Candidate delayPassed(final boolean value) {
            return new Candidate(step, confirmed, park, resumedAt, value, budgetEnded, owned, versionRead,
                    templateLines);
        }

        private Candidate budgetEnded(final boolean value) {
            return new Candidate(step, confirmed, park, resumedAt, delayPassed, value, owned, versionRead,
                    templateLines);
        }

        private Candidate owned(final boolean value) {
            return new Candidate(step, confirmed, park, resumedAt, delayPassed, budgetEnded, value, versionRead,
                    templateLines);
        }

        private Candidate versionRead(final Integer value) {
            return new Candidate(step, confirmed, park, resumedAt, delayPassed, budgetEnded, owned, value,
                    templateLines);
        }

        private Candidate templateLines(final Integer value) {
            return new Candidate(step, confirmed, park, resumedAt, delayPassed, budgetEnded, owned, versionRead,
                    value);
        }
    }
}

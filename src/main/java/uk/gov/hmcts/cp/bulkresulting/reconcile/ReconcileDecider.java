package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SharedDayRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;

/**
 * Decides what one row's reads mean (006 data-model.md, Settling; FR-012, FR-013). Pure: it writes
 * nothing and reads nothing but its arguments.
 *
 * <p>Built so far (006 tasks.md, T030 and T034): settling, the give-up and the give-up check. The share
 * lines are judged by 004's {@link SharedDayRule} over the row's target offences, a line being this
 * batch's by {@link ResultLineIds#isThisBatchs} with the batch template's line count. The first rule that
 * holds: (a) shared, one of the lines this batch's: SUCCESS, with the submitter as the sharer and the
 * start of this batch's latest shared day in Europe/London; (b) shared, none this batch's:
 * SHARED_ELSEWHERE, with the first shared line's sharer and the start of the latest shared day; (c) parked
 * CONFLICT_PENDING, the day not shared or partly shared, and the settle delay passed: CONFLICT; (e) past
 * the give-up deadline {@code D}: NOT_SHARED (OUTCOME_NOT_CONFIRMED), verified when the day read not
 * shared and unverified when it read partly shared or the read failed; or, parked
 * ALL_TARGETS_SHARED_PENDING, SHARED_ELSEWHERE (UNATTRIBUTED) with no check. A refused read makes the row
 * NOT_ELIGIBLE (NOT_PERMITTED), except on an ALL_TARGETS_SHARED_PENDING park, where it is a failed read; a
 * failed read never counts as not shared. Otherwise the row is unchanged.</p>
 *
 * <p>Built with User Story 4 (006 tasks.md, T042): (d), the resume and the save resend. A resume or save-resend
 * candidate whose day reads not shared has its draft read ({@link #needsDraft}), and is decided from both
 * reads ({@link #decide(UnconfirmedRow, ReadOutcome, ReadOutcome)}). A partly shared day never resumes a row.</p>
 */
public class ReconcileDecider {

    /** The zone a shared day starts in, as 004 and 005 write {@code shared_at}. */
    private static final ZoneId LONDON = ZoneId.of("Europe/London");
    /** The steps past the save at which a row may stop: a resume needs the ownership record there. */
    private static final Set<Step> PAST_SAVE = Set.of(Step.DRAFT_SAVED, Step.ATTENDANCE_SENT, Step.SHARE_SENT);
    /** No version: another writer's draft, in the compressed form. */
    private static final int NO_VERSION = -1;

    /**
     * The decision for one UNCONFIRMED row from its share read. A row whose batch template gives no line
     * count ({@link UnconfirmedRow#templateLineCount()} null) is left unchanged: without the count this
     * batch's lines cannot be told from another sharer's, so a shared day is never settled as
     * SHARED_ELSEWHERE for want of it (the runner hands no such row here and counts it as carried forward).
     *
     * @param row   the row
     * @param share the share read
     * @return the decision
     * @throws IllegalArgumentException when the read is a draft answer, which is no share read
     */
    // Every variant is named so a new one fails to compile; three carry nothing the decision uses.
    @SuppressWarnings("PMD.UnusedLocalVariable")
    public RowDecision decide(final UnconfirmedRow row, final ReadOutcome share) {
        final RowDecision decision;
        if (row.templateLineCount() == null) {
            decision = new RowDecision.Unchanged();
        } else {
            decision = switch (share) {
                case ReadOutcome.ShareLines lines -> judged(row, lines.lines());
                case ReadOutcome.Refused refused -> row.park() == Park.ALL_TARGETS_SHARED_PENDING
                        ? givenUpOrUnchanged(row, false)
                        : new RowDecision.NotEligible(ReconcileFailureCode.NOT_PERMITTED);
                case ReadOutcome.Failed failed -> givenUpOrUnchanged(row, false);
                case ReadOutcome.DraftAnswer draft ->
                        throw new IllegalArgumentException("A draft answer is not a share read");
            };
        }
        return decision;
    }

    /**
     * The decision for a row from its share read and then its draft read (006 data-model.md, Resume and Save
     * resend; FR-016, FR-017, FR-017a, FR-020). A row whose share read does not call for a draft read
     * ({@link #needsDraft} false: no candidate, or the day not read as not shared) is decided from its share
     * read alone. For a candidate stopped past its save: hearing's draft at {@code version_read + 1} with the
     * ownership record naming this batch at that version resumes it, at ATTENDANCE_SENT with no defendant
     * awaited when any defendant is confirmed, otherwise at DRAFT_SAVED; any other draft does not. For a
     * candidate stopped at its save: the day's version (a draft, or none at that version; the targets
     * answer's 0 included) equal to {@code version_read} sends the save again; any other draft does not (a
     * draft at {@code version_read + 1} is given up at its deadline, bulk unable to prove it wrote it). A
     * refused draft read makes the row NOT_ELIGIBLE (NOT_PERMITTED); a failed one leaves it unchanged. A
     * candidate is within its budget, so a row not resumed is unchanged.
     *
     * @param row   the row
     * @param share the share read
     * @param draft the draft read
     * @return the decision
     * @throws IllegalArgumentException when the draft read is a share answer, which is no draft read
     */
    public RowDecision decide(final UnconfirmedRow row, final ReadOutcome share, final ReadOutcome draft) {
        final RowDecision decision;
        if (draft instanceof ReadOutcome.ShareLines) {
            throw new IllegalArgumentException("A share answer is not a draft read");
        } else if (needsDraft(row, share)) {
            decision = fromDraftRead(row, draft);
        } else {
            decision = decide(row, share);
        }
        return decision;
    }

    /** A candidate's decision from its draft read, its day read not shared. */
    private static RowDecision fromDraftRead(final UnconfirmedRow row, final ReadOutcome draft) {
        final RowDecision decision;
        if (draft instanceof ReadOutcome.DraftAnswer answer) {
            decision = fromDraft(row, answer.draft());
        } else if (draft instanceof ReadOutcome.Refused) {
            decision = new RowDecision.NotEligible(ReconcileFailureCode.NOT_PERMITTED);
        } else {
            // A failed draft read: the share read showed the day not shared, and a candidate is within its budget.
            decision = givenUpOrUnchanged(row, true);
        }
        return decision;
    }

    /**
     * Whether a row's share read calls for its draft read (006 data-model.md, When each read is made;
     * FR-011): only for a resume or save-resend candidate whose share read succeeded showing the day not
     * shared (never partly shared).
     *
     * @param row   the row
     * @param share the share read
     * @return true when the draft is to be read
     */
    public boolean needsDraft(final UnconfirmedRow row, final ReadOutcome share) {
        return candidate(row) && share instanceof ReadOutcome.ShareLines lines
                && judge(lines.lines(), row.targetOffenceIds(), row.bulkId(), row.hearingId(),
                        row.templateLineCount()) instanceof SharedDayRule.NotShared;
    }

    /**
     * A resume or save-resend candidate (data-model.md, When each read is made): its template gives a line count
     * and it has a version read; not parked, never resumed, its settle delay passed and its budget not ended; and
     * either stopped at its save (DRAFT_SENT, no ownership record needed) or past it with the ownership record
     * naming this batch at {@code version_read + 1}.
     */
    private static boolean candidate(final UnconfirmedRow row) {
        return row.templateLineCount() != null && row.versionRead() != null && row.park() == Park.NONE
                && row.resumedAt() == null && row.settleDelayPassed() && !row.budgetEnded()
                && (row.step() == Step.DRAFT_SENT || PAST_SAVE.contains(row.step()) && row.ownedAtNextVersion());
    }

    /** A candidate's decision from hearing's draft: a resume, a save resend, or unchanged. */
    private static RowDecision fromDraft(final UnconfirmedRow row, final HearingDraft draft) {
        final int read = row.versionRead();
        final RowDecision decision;
        if (row.step() == Step.DRAFT_SENT) {
            decision = dayVersion(draft) == read ? new RowDecision.SaveResend() : new RowDecision.Unchanged();
        } else if (draft instanceof HearingDraft.Versioned versioned && versioned.version() == read + 1) {
            decision = new RowDecision.Resume(row.confirmedDefendantIds().isEmpty() ? Step.DRAFT_SAVED
                    : Step.ATTENDANCE_SENT);
        } else {
            decision = new RowDecision.Unchanged();
        }
        return decision;
    }

    /** The day's version a draft answer shows, or -1 for another writer's draft, which carries none. */
    private static int dayVersion(final HearingDraft draft) {
        int version = NO_VERSION;
        if (draft instanceof HearingDraft.Versioned versioned) {
            version = versioned.version();
        } else if (draft instanceof HearingDraft.None none) {
            version = none.version();
        }
        return version;
    }

    /**
     * The result of a check of an unverified NOT_SHARED give-up (data-model.md, Give-up check states;
     * FR-021a), always a {@link RowDecision.CheckOutcome}: the day shared with one of this batch's lines is
     * CORRECTED, with the submitter as the sharer and the start of this batch's latest shared day in
     * Europe/London; not shared, or shared by others only, is VERIFIED; partly shared, a failed or a refused
     * read records only the check time (no state). A give-up whose batch template gives no line count also
     * records only the check time: without the count this batch's lines cannot be told apart.
     *
     * @param row   the give-up
     * @param share the share read
     * @return the decision
     * @throws IllegalArgumentException when the read is a draft answer, which is no share read
     */
    // Every variant is named so a new one fails to compile; three carry nothing the decision uses.
    @SuppressWarnings("PMD.UnusedLocalVariable")
    public RowDecision check(final GiveUpCheckRow row, final ReadOutcome share) {
        final RowDecision checkedOnly = new RowDecision.CheckOutcome(null, null, null);
        return switch (share) {
            case ReadOutcome.ShareLines lines -> row.templateLineCount() == null ? checkedOnly : checked(row, lines);
            case ReadOutcome.Refused refused -> checkedOnly;
            case ReadOutcome.Failed failed -> checkedOnly;
            case ReadOutcome.DraftAnswer draft -> throw new IllegalArgumentException("A draft answer is not a share read");
        };
    }

    // Every answer is named so a new one fails to compile; two carry nothing the decision uses.
    @SuppressWarnings("PMD.UnusedLocalVariable")
    private static RowDecision checked(final GiveUpCheckRow row, final ReadOutcome.ShareLines lines) {
        return switch (judge(lines.lines(), row.targetOffenceIds(), row.bulkId(), row.hearingId(),
                row.templateLineCount())) {
            case SharedDayRule.Shared shared when shared.thisBatchs() -> new RowDecision.CheckOutcome(
                    GiveUpCheck.CORRECTED, row.createdBy(), startOf(shared.successSharedOn()));
            case SharedDayRule.Shared shared -> new RowDecision.CheckOutcome(GiveUpCheck.VERIFIED, null, null);
            case SharedDayRule.NotShared none -> new RowDecision.CheckOutcome(GiveUpCheck.VERIFIED, null, null);
            case SharedDayRule.PartlyShared partly -> new RowDecision.CheckOutcome(null, null, null);
        };
    }

    /** (e): past the deadline, given up (unverified unless the day read not shared); otherwise unchanged. */
    private static RowDecision givenUpOrUnchanged(final UnconfirmedRow row, final boolean readNotShared) {
        final RowDecision decision;
        if (row.deadlinePassed() && row.park() == Park.ALL_TARGETS_SHARED_PENDING) {
            decision = new RowDecision.GiveUp(ReconcileStatus.SHARED_ELSEWHERE, ReconcileFailureCode.UNATTRIBUTED, null);
        } else if (row.deadlinePassed()) {
            decision = new RowDecision.GiveUp(ReconcileStatus.NOT_SHARED, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED,
                    readNotShared ? GiveUpCheck.VERIFIED : GiveUpCheck.UNVERIFIED);
        } else {
            decision = new RowDecision.Unchanged();
        }
        return decision;
    }

    private static SharedDayRule.Answer judge(final List<ShareLine> lines, final Set<UUID> targets, final UUID bulkId,
                                              final UUID hearingId, final int templateLines) {
        final Predicate<ShareLine> thisBatchs = line -> ResultLineIds.isThisBatchs(line.resultLineId(), bulkId,
                hearingId, line.offenceId(), templateLines);
        return SharedDayRule.judge(lines, targets, thisBatchs);
    }

    private static RowDecision judged(final UnconfirmedRow row, final List<ShareLine> lines) {
        final SharedDayRule.Answer day = judge(lines, row.targetOffenceIds(), row.bulkId(), row.hearingId(),
                row.templateLineCount());
        final RowDecision decision;
        if (day instanceof SharedDayRule.Shared shared) {
            decision = shared.thisBatchs()
                    ? new RowDecision.Settle(ReconcileStatus.SUCCESS, row.createdBy(), startOf(shared.successSharedOn()))
                    : new RowDecision.Settle(ReconcileStatus.SHARED_ELSEWHERE, shared.sharedBy(),
                            startOf(shared.sharedOn()));
        } else if (row.park() == Park.CONFLICT_PENDING && row.settleDelayPassed()) {
            decision = new RowDecision.Conflict();
        } else {
            decision = givenUpOrUnchanged(row, day instanceof SharedDayRule.NotShared);
        }
        return decision;
    }

    /** The start of the day in Europe/London, as {@code shared_at} records a shared day. */
    private static Instant startOf(final LocalDate day) {
        return day.atStartOfDay(LONDON).toInstant();
    }
}

package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.function.Predicate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SharedDayRule;

/**
 * Decides what one row's reads mean (006 data-model.md, Settling; FR-012, FR-013). Pure: it writes
 * nothing and reads nothing but its arguments.
 *
 * <p>Built so far (006 tasks.md, T030): settling. The share lines are judged by 004's
 * {@link SharedDayRule} over the row's target offences, a line being this batch's by
 * {@link ResultLineIds#isThisBatchs} with the batch template's line count. The first rule that holds:
 * (a) shared, one of the lines this batch's: SUCCESS, with the submitter as the sharer and the start of
 * this batch's latest shared day in Europe/London; (b) shared, none this batch's: SHARED_ELSEWHERE,
 * with the first shared line's sharer and the start of the latest shared day; (c) parked
 * CONFLICT_PENDING, the day not shared or partly shared, and the settle delay passed: CONFLICT.
 * A refused read makes the row NOT_ELIGIBLE (NOT_PERMITTED), except on an ALL_TARGETS_SHARED_PENDING
 * park, where it is a failed read; a failed read never counts as not shared. Otherwise the row is
 * unchanged. Not built yet: the resume and save resend (d) and the give-up (e), each with its story.</p>
 */
public class ReconcileDecider {

    /** The zone a shared day starts in, as 004 and 005 write {@code shared_at}. */
    private static final ZoneId LONDON = ZoneId.of("Europe/London");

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
                        ? new RowDecision.Unchanged()
                        : new RowDecision.NotEligible(ReconcileFailureCode.NOT_PERMITTED);
                case ReadOutcome.Failed failed -> new RowDecision.Unchanged();
                case ReadOutcome.DraftAnswer draft ->
                        throw new IllegalArgumentException("A draft answer is not a share read");
            };
        }
        return decision;
    }

    /**
     * The result of a check of an unverified NOT_SHARED give-up (data-model.md, Give-up check states;
     * FR-021a). Not built yet (006 tasks.md, T034): answers {@link RowDecision.Unchanged}.
     *
     * @param row   the give-up
     * @param share the share read
     * @return the decision
     */
    public RowDecision check(final GiveUpCheckRow row, final ReadOutcome share) {
        return new RowDecision.Unchanged();
    }

    private static RowDecision judged(final UnconfirmedRow row, final List<ShareLine> lines) {
        final int templateLines = row.templateLineCount();
        final Predicate<ShareLine> thisBatchs = line -> ResultLineIds.isThisBatchs(line.resultLineId(), row.bulkId(),
                row.hearingId(), line.offenceId(), templateLines);
        final SharedDayRule.Answer day = SharedDayRule.judge(lines, row.targetOffenceIds(), thisBatchs);
        final RowDecision decision;
        if (day instanceof SharedDayRule.Shared shared) {
            decision = shared.thisBatchs()
                    ? new RowDecision.Settle(ReconcileStatus.SUCCESS, row.createdBy(), startOf(shared.successSharedOn()))
                    : new RowDecision.Settle(ReconcileStatus.SHARED_ELSEWHERE, shared.sharedBy(),
                            startOf(shared.sharedOn()));
        } else if (row.park() == Park.CONFLICT_PENDING && row.settleDelayPassed()) {
            decision = new RowDecision.Conflict();
        } else {
            decision = new RowDecision.Unchanged();
        }
        return decision;
    }

    /** The start of the day in Europe/London, as {@code shared_at} records a shared day. */
    private static Instant startOf(final LocalDate day) {
        return day.atStartOfDay(LONDON).toInstant();
    }
}

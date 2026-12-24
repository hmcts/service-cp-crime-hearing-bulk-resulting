package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DraftOwners;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingQueries;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;

/**
 * The read step (004 User Story 3; FR-019 to FR-022): reads the hearing as the submitter and decides
 * whether it is settled or saved at L + 1. Writes nothing; the worker records the decision. No
 * permission is read here: bulk authorisation is granted at submission for the accepted batch's lifetime
 * (FR-018), and every query is made as the submitter, so hearing's own access control applies.
 *
 * <ol>
 *     <li>{@code get.hearing}. When the batch's day is flagged shared (the day's flag, or the
 *     hearing-level flag on a hearing whose one day is the batch's date), {@code get-share-result-v2} and the
 *     shared-day rule settle it (FR-020): SUCCESS, SHARED_ELSEWHERE, NOT_ELIGIBLE (PARTLY_SHARED),
 *     or, flagged with no shared line, a back-off.</li>
 *     <li>Otherwise the first failing check of MULTI_DAY, WRONG_DATE, WRONG_COURT, HAS_APPLICATION,
 *     NO_OFFENCES (FR-019a).</li>
 *     <li>Otherwise {@code get-draft-result-v2} (FR-021): no draft is L = 0, or L = the version of an
 *     empty draft (plan.md, Draft rule); a versioned draft whose
 *     version the draft-ownership record names is bulk's own leftover, L = that version; any other
 *     draft is DRAFT_IN_PROGRESS.</li>
 * </ol>
 *
 * <p>Every query result is classified by FR-034's query column. Details carry the step, dependency
 * and status or failure kind only (FR-042).</p>
 */
public class ReadStep {

    private static final String STEP_READ = "step=read";
    private static final String HEARING = STEP_READ + ";dependency=hearing;";
    /** Not a failure, so no failure detail (FR-042). */
    private static final ReadDecision SETTLED_DRAFT_IN_PROGRESS =
            new ReadDecision.Settled(FinalOutcome.DRAFT_IN_PROGRESS, null);

    private final HearingQueries queries;
    private final DraftOwners draftOwners;

    /**
     * Creates the step.
     *
     * @param queries     hearing's queries
     * @param draftOwners the draft-ownership record
     */
    public ReadStep(final HearingQueries queries, final DraftOwners draftOwners) {
        this.queries = queries;
        this.draftOwners = draftOwners;
    }

    /**
     * Reads one claimed row's hearing.
     *
     * @param row the claimed row
     * @return the decision
     */
    public ReadDecision read(final PipelineRow row) {
        final UUID hearingId = row.ref().hearingId();
        final UUID submitter = row.batch().submitterId();
        return use(queries.hearing(hearingId, submitter), hearing -> dayFlaggedShared(hearing, row.batch().hearingDate())
                ? use(queries.shareResult(hearingId, row.batch().hearingDate(), submitter),
                    lines -> sharedDay(row, hearing, lines))
                : ineligible(hearing, row.batch()).<ReadDecision>map(code -> new ReadDecision.Settled(code, STEP_READ))
                    .orElseGet(() -> use(queries.draft(hearingId, row.batch().hearingDate(), submitter),
                            draft -> draft(row, hearing, draft))));
    }

    private static boolean dayFlaggedShared(final HearingRead hearing, final LocalDate date) {
        final List<HearingRead.Day> days = hearing.days();
        return days.stream().anyMatch(day -> date.equals(day.day()) && day.hasSharedResults())
                || hearing.hearingShared() && days.size() == 1 && date.equals(days.getFirst().day());
    }

    private static ReadDecision sharedDay(final PipelineRow row, final HearingRead hearing,
                                          final List<ShareLine> lines) {
        final Predicate<ShareLine> thisBatchs = line -> ResultLineIds.isThisBatchs(line.resultLineId(),
                row.ref().bulkId(), row.ref().hearingId(), line.offenceId(), row.batch().templateLineCount());
        final Set<UUID> targets = hearing.targets().offenceIds();
        final SharedDayRule.Answer answer = SharedDayRule.judge(lines, targets, thisBatchs);
        final ReadDecision decision;
        if (answer instanceof SharedDayRule.Shared shared) {
            decision = shared.thisBatchs()
                    ? new ReadDecision.Succeeded(shared.successSharedOn())
                    : new ReadDecision.SharedElsewhere(shared.sharedBy(), shared.sharedOn());
        } else if (answer instanceof SharedDayRule.PartlyShared) {
            decision = new ReadDecision.Settled(FinalOutcome.PARTLY_SHARED, STEP_READ);
        } else {
            decision = new ReadDecision.BackOff(HEARING + "failure=shared-flag-without-lines");
        }
        return decision;
    }

    /** The first failing check, in FR-019a's order. */
    private static Optional<FinalOutcome> ineligible(final HearingRead hearing, final BatchFacts batch) {
        final List<Map.Entry<FinalOutcome, Boolean>> checks = List.of(
                Map.entry(FinalOutcome.MULTI_DAY, hearing.days().size() > 1),
                Map.entry(FinalOutcome.WRONG_DATE, hearing.days().isEmpty()
                        || !batch.hearingDate().equals(hearing.days().getFirst().day())),
                Map.entry(FinalOutcome.WRONG_COURT, !batch.courtCentreId().equals(hearing.courtCentreId())),
                Map.entry(FinalOutcome.HAS_APPLICATION, hearing.hasApplication()),
                Map.entry(FinalOutcome.NO_OFFENCES, hearing.targets().offenceIds().isEmpty()));
        return checks.stream().filter(Map.Entry::getValue).map(Map.Entry::getKey).findFirst();
    }

    private ReadDecision draft(final PipelineRow row, final HearingRead hearing, final HearingDraft draft) {
        final ReadDecision decision;
        if (draft instanceof HearingDraft.None none) {
            decision = new ReadDecision.Recorded(none.version(), hearing.targets());
        } else if (draft instanceof HearingDraft.Versioned versioned && bulksOwn(row, versioned.version())) {
            decision = new ReadDecision.Recorded(versioned.version(), hearing.targets());
        } else {
            decision = SETTLED_DRAFT_IN_PROGRESS;
        }
        return decision;
    }

    /** Bulk's own leftover draft: the draft-ownership record names this version (002 FR-015's default). */
    private boolean bulksOwn(final PipelineRow row, final int version) {
        return draftOwners.versionWritten(row.ref().hearingId(), row.batch().hearingDate())
                .filter(written -> written == version).isPresent();
    }

    /**
     * A hearing query's result by FR-034's query column: a 401 or 403 is NOT_PERMITTED, hearing's own
     * access control answering for the submitter.
     *
     * @param result   the result
     * @param onAnswer what a usable answer decides
     */
    // Every variant is named so a new one fails to compile; Unreadable carries nothing to use.
    @SuppressWarnings("PMD.UnusedLocalVariable")
    private static <T> ReadDecision use(final QueryResult<T> result, final Function<T, ReadDecision> onAnswer) {
        return switch (result) {
            case QueryResult.Ok<T> ok -> onAnswer.apply(ok.value());
            case QueryResult.Refused<T> refused -> settled(FinalOutcome.NOT_PERMITTED, "status=" + refused.status());
            case QueryResult.Unavailable<T> unavailable -> new ReadDecision.BackOff(HEARING + unavailable.detail());
            case QueryResult.Rejected<T> rejected -> settled(FinalOutcome.REQUEST_REJECTED,
                    "status=" + rejected.status());
            case QueryResult.Unreadable<T> unreadable -> settled(FinalOutcome.UNREADABLE_RESPONSE, "failure=unreadable");
        };
    }

    private static ReadDecision settled(final FinalOutcome outcome, final String cause) {
        return new ReadDecision.Settled(outcome, HEARING + cause);
    }
}

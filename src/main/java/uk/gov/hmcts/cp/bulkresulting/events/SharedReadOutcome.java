package uk.gov.hmcts.cp.bulkresulting.events;

import java.util.List;
import java.util.function.Predicate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SharedDayRule;

/**
 * What the STATE "207" read's answer makes of a row neither final nor parked with
 * ALL_TARGETS_SHARED_PENDING (005 data-model, The STATE "207" rule; contracts/consumed-apis.md,
 * Outcomes of the call). The day is judged by 004's {@link SharedDayRule} over the offences the row
 * read, a line recognised as this batch's by 004's {@link ResultLineIds}; both unchanged. Pure.
 */
final class SharedReadOutcome {

    /** The park a 207 makes when the day is not yet shown shared on every offence read, or the read may pass. */
    /* default */ static final String ALL_TARGETS_SHARED_PENDING = "ALL_TARGETS_SHARED_PENDING";
    private static final String DEPENDENCY = ";dependency=hearing;";
    private static final String FAILURE = "failure=";

    private SharedReadOutcome() {
    }

    /**
     * Judges the answer.
     *
     * @param event  the kept STATE "207"
     * @param row    the row, as the recording transaction found it
     * @param answer hearing's {@code get-share-result-v2} answer
     * @return SUCCESS or NOT_ELIGIBLE or TECHNICAL_FAILURE ({@link Decision.Settle}), SHARED_ELSEWHERE
     *         ({@link Decision.SharedElsewhere}) or the ALL_TARGETS_SHARED_PENDING park ({@link Decision.Park})
     */
    /* default */ static Decision decide(final KeptEvent event, final HearingRowState row,
                                         final QueryResult<List<ShareLine>> answer) {
        final int version = row.rowVersion();
        final String detail = RejectionMapping.detail(event.name(), event.correlationId());
        return switch (answer) {
            case QueryResult.Ok<List<ShareLine>> ok -> sharedDay(event.correlationId(), row, ok.value(), detail);
            case QueryResult.Refused<List<ShareLine>> refused -> new Decision.Settle(version, "NOT_ELIGIBLE",
                    "NOT_PERMITTED", detail + DEPENDENCY + "status=" + refused.status(), null, null);
            case QueryResult.Rejected<List<ShareLine>> rejected -> new Decision.Settle(version, "TECHNICAL_FAILURE",
                    "REQUEST_REJECTED", detail + DEPENDENCY + "status=" + rejected.status(), null, null);
            case QueryResult.Unavailable<List<ShareLine>> unavailable -> new Decision.Park(version,
                    ALL_TARGETS_SHARED_PENDING, detail + DEPENDENCY + statusOrKind(unavailable.detail()));
            case QueryResult.Unreadable() -> new Decision.Park(version,
                    ALL_TARGETS_SHARED_PENDING, detail + DEPENDENCY + "kind=unreadable");
        };
    }

    private static Decision sharedDay(final CorrelationId id, final HearingRowState row, final List<ShareLine> lines,
                                      final String detail) {
        final ReadTargets targets = row.readTargets();
        if (targets == null) {
            throw new IllegalStateException("A row recording a share has no targets read");
        }
        final Predicate<ShareLine> thisBatchs = line -> ResultLineIds.isThisBatchs(line.resultLineId(), id.bulkId(),
                id.hearingId(), line.offenceId(), row.batch().templateLineCount());
        final SharedDayRule.Answer day = SharedDayRule.judge(lines, targets.offenceIds(), thisBatchs);
        final Decision decision;
        if (day instanceof SharedDayRule.Shared shared && shared.thisBatchs()) {
            decision = new Decision.Settle(row.rowVersion(), "SUCCESS", null, null, null, null,
                    new Decision.ReadShare(shared.successSharedBy(), shared.successSharedOn()));
        } else if (day instanceof SharedDayRule.Shared shared) {
            decision = new Decision.SharedElsewhere(row.rowVersion(), shared.sharedBy(), shared.sharedOn());
        } else {
            // Partly shared, or no line shown shared: the read lags hearing's 207, which said every offence
            // of bulk's share is shared, so the row is parked rather than settled (FR-018).
            decision = new Decision.Park(row.rowVersion(), ALL_TARGETS_SHARED_PENDING, detail);
        }
        return decision;
    }

    /** 004's bounded cause: {@code status=<n>} kept, {@code failure=<kind>} written as {@code kind=<kind>}. */
    private static String statusOrKind(final String cause) {
        return cause.startsWith(FAILURE) ? "kind=" + cause.substring(FAILURE.length()) : cause;
    }
}

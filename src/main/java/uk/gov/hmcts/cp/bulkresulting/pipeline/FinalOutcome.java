package uk.gov.hmcts.cp.bulkresulting.pipeline;

/**
 * A final status the worker moves a row to, with its bounded failure code. {@link #SUCCESS} names the
 * status only: a read step's SUCCESS is {@code ReadDecision.Succeeded}, written by
 * {@code HearingRows.finishSuccess} with who shared the day and when, never through {@code finish} or a
 * {@code ReadDecision.Settled}.
 *
 * @param status      the row status
 * @param failureCode the failure code, or null for SUCCESS and DRAFT_IN_PROGRESS
 */
public record FinalOutcome(String status, String failureCode) {

    private static final String NOT_ELIGIBLE = "NOT_ELIGIBLE";
    private static final String TECHNICAL_FAILURE = "TECHNICAL_FAILURE";

    /** 401 or 403 on a command. */
    public static final FinalOutcome NOT_PERMITTED = new FinalOutcome(NOT_ELIGIBLE, "NOT_PERMITTED");
    /** Any other refused status. */
    public static final FinalOutcome REQUEST_REJECTED = new FinalOutcome(TECHNICAL_FAILURE, "REQUEST_REJECTED");
    /** The step's 15-minute budget is spent. */
    public static final FinalOutcome DEPENDENCY_UNAVAILABLE =
            new FinalOutcome(TECHNICAL_FAILURE, "DEPENDENCY_UNAVAILABLE");
    /** A 2xx that cannot be read or lacks what the step needs. */
    public static final FinalOutcome UNREADABLE_RESPONSE = new FinalOutcome(TECHNICAL_FAILURE, "UNREADABLE_RESPONSE");
    /** The day is shared on every offence read, with one of this batch's lines (its status only; see above). */
    public static final FinalOutcome SUCCESS = new FinalOutcome("SUCCESS", null);
    /** Someone else's draft. */
    public static final FinalOutcome DRAFT_IN_PROGRESS = new FinalOutcome("DRAFT_IN_PROGRESS", null);
    /** The day is shared on only some offences read. */
    public static final FinalOutcome PARTLY_SHARED = new FinalOutcome(NOT_ELIGIBLE, "PARTLY_SHARED");
    /** The hearing has more than one day. */
    public static final FinalOutcome MULTI_DAY = new FinalOutcome(NOT_ELIGIBLE, "MULTI_DAY");
    /** The hearing is not on the batch's date. */
    public static final FinalOutcome WRONG_DATE = new FinalOutcome(NOT_ELIGIBLE, "WRONG_DATE");
    /** The hearing is not at the batch's court centre. */
    public static final FinalOutcome WRONG_COURT = new FinalOutcome(NOT_ELIGIBLE, "WRONG_COURT");
    /** The hearing has a court application. */
    public static final FinalOutcome HAS_APPLICATION = new FinalOutcome(NOT_ELIGIBLE, "HAS_APPLICATION");
    /** The access re-check found the submitter's permission gone (FR-018b). */
    public static final FinalOutcome PERMISSION_WITHDRAWN = new FinalOutcome(NOT_ELIGIBLE, "PERMISSION_WITHDRAWN");
    /** The hearing has no offence. */
    public static final FinalOutcome NO_OFFENCES = new FinalOutcome(NOT_ELIGIBLE, "NO_OFFENCES");
    /** A template line or prompt with no result definition on the hearing date: it cannot be drafted (FR-025). */
    public static final FinalOutcome TEMPLATE_LINK = new FinalOutcome(TECHNICAL_FAILURE, "TEMPLATE_LINK");
}

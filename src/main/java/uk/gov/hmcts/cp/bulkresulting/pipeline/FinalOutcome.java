package uk.gov.hmcts.cp.bulkresulting.pipeline;

/**
 * A final status this slice's worker moves a row to, with its bounded failure code.
 *
 * @param status      the row status
 * @param failureCode the failure code
 */
public record FinalOutcome(String status, String failureCode) {

    /** 401 or 403 on a command. */
    public static final FinalOutcome NOT_PERMITTED = new FinalOutcome("NOT_ELIGIBLE", "NOT_PERMITTED");
    /** Any other refused status. */
    public static final FinalOutcome REQUEST_REJECTED = new FinalOutcome("TECHNICAL_FAILURE", "REQUEST_REJECTED");
    /** The step's 15-minute budget is spent. */
    public static final FinalOutcome DEPENDENCY_UNAVAILABLE =
            new FinalOutcome("TECHNICAL_FAILURE", "DEPENDENCY_UNAVAILABLE");
}

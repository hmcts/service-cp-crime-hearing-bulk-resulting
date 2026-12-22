package uk.gov.hmcts.cp.bulkresulting.submit;

import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;

/** Submission boundary used by the batch controller. */
public interface BatchSubmissionService {

    /**
     * Submits one batch on behalf of the caller.
     *
     * @param caller the submitter
     * @param submission the requested hearings and template
     * @return the accepted batch
     */
    SubmitResult.Accepted submit(CallerContext caller, Submission submission);

    /**
     * Told of a submit refused at the request step (plan, Order of work, step 2) before it reached
     * {@link #submit}: an unreadable body, a property the contract does not declare, a missing or
     * malformed field, or a model the controller cannot map. Nothing is decided yet, so the report
     * carries no court, date or reference. By default nothing is reported (the UI stub reports nothing).
     *
     * @param requested the hearing ids the request named; 0 when the body could not be read; null when
     *                  the count is unknown, the refusal coming before any body was bound
     */
    default void requestRefused(final Integer requested) {
        // The UI stub reports no submit.
    }
}

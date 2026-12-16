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
}

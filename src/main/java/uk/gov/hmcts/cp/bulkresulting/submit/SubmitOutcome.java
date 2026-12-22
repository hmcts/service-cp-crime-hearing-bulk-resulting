package uk.gov.hmcts.cp.bulkresulting.submit;

import uk.gov.hmcts.cp.bulkresulting.search.TooManyResultsException;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateRefusedException;

/**
 * The problem code a refused submit answers, for its summary: the code the problem handler gives the
 * same failure (plan, Refusal mapping), or {@code INTERNAL_ERROR} for a failure the submit does not
 * expect.
 */
final class SubmitOutcome {

    private static final String DEPENDENCY_FAILED = "DEPENDENCY_FAILED";
    private static final String DEPENDENCY_UNAVAILABLE = "DEPENDENCY_UNAVAILABLE";

    private SubmitOutcome() {
    }

    /**
     * The outcome of a refused submit.
     *
     * @param refusal the failure the submit passes on
     * @return its problem code
     */
    /* default */ static String outcomeOf(final RuntimeException refusal) {
        final String outcome;
        if (refusal instanceof SubmitRequestRefusedException refused) {
            outcome = refused.getCode().name();
        } else if (refusal instanceof HearingCheckRefusedException refused) {
            outcome = refused.getCode();
        } else if (refusal instanceof TemplateRefusedException refused) {
            outcome = refused.getCode().name();
        } else if (refusal instanceof NoHearingsTakenException) {
            outcome = "NO_HEARINGS_TAKEN";
        } else if (refusal instanceof BulkIdReusedException) {
            outcome = "BULK_ID_REUSED";
        } else if (refusal instanceof TooManyResultsException) {
            outcome = "TOO_MANY_RESULTS";
        } else if (refusal instanceof SubmitterProfileException profile) {
            outcome = profile.isUnavailable() ? "AUTHORISATION_UNAVAILABLE" : DEPENDENCY_FAILED;
        } else if (refusal instanceof CpDependencyException dependency) {
            outcome = dependency(dependency.getKind());
        } else if (refusal instanceof BatchStoreUnavailableException) {
            outcome = DEPENDENCY_UNAVAILABLE;
        } else {
            outcome = "INTERNAL_ERROR";
        }
        return outcome;
    }

    private static String dependency(final CpDependencyException.Kind kind) {
        return switch (kind) {
            case ACCESS_DENIED -> "DEPENDENCY_ACCESS_DENIED";
            case UNAVAILABLE -> DEPENDENCY_UNAVAILABLE;
            case BAD_RESPONSE -> DEPENDENCY_FAILED;
        };
    }
}

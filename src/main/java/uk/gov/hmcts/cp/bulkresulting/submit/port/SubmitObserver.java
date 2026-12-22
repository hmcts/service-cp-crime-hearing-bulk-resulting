package uk.gov.hmcts.cp.bulkresulting.submit.port;

import uk.gov.hmcts.cp.bulkresulting.submit.SubmitSummary;

/**
 * Where the submit reports how it ended (003 FR-033; plan, Logging): called exactly once per submit
 * that reaches the service, accepted or refused, after the answer is decided and before it is
 * written, and never changing it. The default bean is the {@code telemetry} adapter's
 * {@code LoggingSubmitObserver}; a later feature may supply its own, which replaces it.
 *
 * <p>An implementation MUST NOT throw: it reports, it never decides. Should one throw all the same,
 * the submit attaches the failure to a refusal as suppressed and passes the refusal on, and after an
 * accepted take passes the failure on rather than swallowing it.</p>
 */
public interface SubmitObserver {

    /**
     * The submit has decided its answer.
     *
     * @param summary what the submit decided, with identifiers and counts only
     */
    void submitFinished(SubmitSummary summary);
}

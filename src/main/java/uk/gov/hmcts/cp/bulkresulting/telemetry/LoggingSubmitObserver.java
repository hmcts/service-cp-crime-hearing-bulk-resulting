package uk.gov.hmcts.cp.bulkresulting.telemetry;

import uk.gov.hmcts.cp.bulkresulting.submit.SubmitSummary;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitObserver;

/**
 * The default {@link SubmitObserver} (003 plan, Logging), until 007 supplies its own.
 */
public class LoggingSubmitObserver implements SubmitObserver {

    @Override
    public void submitFinished(final SubmitSummary summary) {
        // Not built yet (T033).
    }
}

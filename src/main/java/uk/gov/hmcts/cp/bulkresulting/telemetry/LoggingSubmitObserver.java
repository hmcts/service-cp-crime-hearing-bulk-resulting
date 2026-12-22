package uk.gov.hmcts.cp.bulkresulting.telemetry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitSummary;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitObserver;

/**
 * The default {@link SubmitObserver} (003 plan, Logging), until 007 supplies its own: writes the one
 * INFO {@code submit completed} line per submit, with field names from 007's telemetry contract:
 * {@code outcome}, {@code courtCentreId} and {@code hearingDate} once hearing has shown them, the
 * {@code bulkId} or, when withheld, the {@code batchRef} once decided, {@code requested} ({@code unknown}
 * for a request-step refusal whose body was never bound),
 * {@code taken}, {@code notTaken}, {@code calls} by dependency and {@code elapsedMs}. Identifiers and
 * counts only: never the submitter's id, the clerk's name, a prompt value, a body or a defendant field.
 */
public class LoggingSubmitObserver implements SubmitObserver {

    private static final Logger LOGGER = LoggerFactory.getLogger(LoggingSubmitObserver.class);

    @Override
    public void submitFinished(final SubmitSummary summary) {
        final StringBuilder line = new StringBuilder(160).append("submit completed: outcome=")
                .append(summary.outcome());
        if (summary.courtCentreId() != null) {
            line.append(", courtCentreId=").append(summary.courtCentreId());
        }
        if (summary.hearingDate() != null) {
            line.append(", hearingDate=").append(summary.hearingDate());
        }
        if (summary.bulkId() != null) {
            line.append(", bulkId=").append(summary.bulkId());
        }
        if (summary.batchRef() != null) {
            line.append(", batchRef=").append(summary.batchRef());
        }
        line.append(", requested=").append(summary.requested() == null ? "unknown" : summary.requested())
                .append(", taken=").append(summary.taken())
                .append(", notTaken=").append(summary.notTaken())
                .append(", calls=").append(summary.calls())
                .append(", elapsedMs=").append(summary.elapsed().toMillis());
        LOGGER.info("{}", line);
    }
}

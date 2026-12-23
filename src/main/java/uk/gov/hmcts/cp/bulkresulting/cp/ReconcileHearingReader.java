package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.Duration;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.HearingRecordReader;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReadOutcome;
import uk.gov.hmcts.cp.bulkresulting.reconcile.UnconfirmedRow;

/**
 * Reconcile's reads of hearing's record, as the batch's submitter (006 contracts/consumed-apis.md).
 */
public class ReconcileHearingReader implements HearingRecordReader {

    private final HearingReadClient client;

    /**
     * Creates the reader over its own hearing read client.
     *
     * @param baseUrl        {@code CP_BASE_URL}
     * @param connectTimeout reconcile's connect timeout
     * @param readTimeout    reconcile's read timeout
     * @param observer       004's call hook
     */
    public ReconcileHearingReader(final String baseUrl, final Duration connectTimeout, final Duration readTimeout,
                                  final CallObserver observer) {
        this.client = new HearingReadClient(baseUrl, connectTimeout, readTimeout, observer);
    }

    @Override
    public ReadOutcome readShare(final UnconfirmedRow row) {
        return new ReadOutcome.Failed("failure=unbuilt");
    }

    @Override
    public ReadOutcome readDraft(final UnconfirmedRow row) {
        return new ReadOutcome.Failed("failure=unbuilt");
    }

    /** The points of a read at which a test may pause it. */
    public enum PausePoint {
        /** After the read returned, before its outcome is handed back. */
        AFTER_READ
    }

    /**
     * A test-only pause point: does nothing here, and nothing in the service overrides it, as 004's
     * {@code JdbcHearingRows.pauseAt}. A suite's subclass overrides it to change a row, or pass the
     * cutoff, between a read and the write that acts on it. It is given the point only.
     *
     * @param point where the read is
     */
    protected void pauseAt(final PausePoint point) {
        // No pause in the service: only a test's subclass stalls here.
    }
}

package uk.gov.hmcts.cp.bulkresulting.reconcile;

/**
 * Hearing's record of one row's day, read as the batch's submitter with no system-user fallback (006
 * FR-011; contracts/consumed-apis.md): one attempt per read, the raw answer returned and judged by the
 * core.
 */
public interface HearingRecordReader {

    /**
     * {@code hearing.get-share-result-v2} for the row's hearing on its batch's hearing date.
     *
     * @param row the row
     * @return the lines, or why there are none
     */
    ReadOutcome readShare(UnconfirmedRow row);

    /**
     * {@code hearing.get-draft-result-v2} for the row's hearing on its batch's hearing date.
     *
     * @param row the row
     * @return the draft's classification, or why there is none
     */
    ReadOutcome readDraft(UnconfirmedRow row);
}

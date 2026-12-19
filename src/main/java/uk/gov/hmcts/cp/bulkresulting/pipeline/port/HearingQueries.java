package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.HearingRead;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;

/**
 * Hearing's queries, as the submitter: one request each, no retry, the result classified by FR-034's
 * query column and nothing else.
 */
public interface HearingQueries {

    /**
     * {@code hearing.get.hearing}.
     *
     * @param hearingId   the hearing
     * @param submitterId the submitter
     * @return the hearing
     */
    QueryResult<HearingRead> hearing(UUID hearingId, UUID submitterId);

    /**
     * {@code hearing.get-draft-result-v2}.
     *
     * @param hearingId   the hearing
     * @param day         the hearing day
     * @param submitterId the submitter
     * @return the draft answer, classified by the shared parser
     */
    QueryResult<HearingDraft> draft(UUID hearingId, LocalDate day, UUID submitterId);

    /**
     * {@code hearing.get-share-result-v2}.
     *
     * @param hearingId   the hearing
     * @param day         the hearing day
     * @param submitterId the submitter
     * @return the lines, in hearing's order
     */
    QueryResult<List<ShareLine>> shareResult(UUID hearingId, LocalDate day, UUID submitterId);
}

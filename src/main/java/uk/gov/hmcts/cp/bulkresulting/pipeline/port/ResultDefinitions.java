package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultDefinition;

/**
 * Reference data's notepad definitions on a date, for the save (004 contracts/consumed-apis.md,
 * Reference data), read as the submitter: the answer the hearing user interface builds its result form
 * from. The result is classified by FR-034's query column only.
 */
public interface ResultDefinitions {

    /**
     * The definitions of the given short codes on the date, one read per short code per batch on each
     * instance while the answer is held; a short code with no definition on the date is absent. The first
     * short code, in template order, whose read fails gives the result; an answer not in by the answer-by
     * time is unavailable ({@code failure=deadline}).
     *
     * @param bulkId        the batch, whose reads are shared by its hearings
     * @param shortCodes    the template's distinct short codes, in template order
     * @param on            the batch's hearing date
     * @param submitterId   the submitter, sent as {@code CJSCPPUID}
     * @param answerByNanos the {@link System#nanoTime()} by which the answers must be in, so the run still
     *                      has time to write
     * @return the definitions by short code, or why there are none
     */
    QueryResult<Map<String, ResultDefinition>> definitions(UUID bulkId, List<String> shortCodes, LocalDate on,
                                                           UUID submitterId, long answerByNanos);
}

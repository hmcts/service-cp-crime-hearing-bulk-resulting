package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultDefinition;

/**
 * Reference data's result definitions on a date, for the save (004 contracts/consumed-apis.md,
 * Reference data), read as the submitter. The result is classified by FR-034's query column only.
 */
public interface ResultDefinitions {

    /**
     * The definitions of the given ids valid on the date; an id with no definition on the date is absent.
     *
     * @param ids         the template's distinct result definition ids, in template order
     * @param on          the batch's hearing date
     * @param submitterId the submitter, sent as {@code CJSCPPUID}
     * @return the definitions by id, or why there are none
     */
    QueryResult<Map<UUID, ResultDefinition>> definitions(List<UUID> ids, LocalDate on, UUID submitterId);
}

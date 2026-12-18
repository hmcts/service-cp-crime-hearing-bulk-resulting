package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultDefinition;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ResultDefinitions;

/**
 * Reference data's {@code query-result-definitions-by-ids} for the save, as the submitter. Not built yet.
 */
public class ResultDefinitionsClient implements ResultDefinitions {

    /**
     * Creates the client, telling the call hook of each attempt.
     *
     * @param baseUrl        {@code CP_BASE_URL}
     * @param connectTimeout the connect timeout
     * @param readTimeout    the read timeout
     * @param observer       the call hook
     */
    public ResultDefinitionsClient(final String baseUrl, final Duration connectTimeout, final Duration readTimeout,
                                   final CallObserver observer) {
        // Not built yet.
    }

    @Override
    public QueryResult<Map<UUID, ResultDefinition>> definitions(final List<UUID> ids, final LocalDate on,
                                                                final UUID submitterId) {
        return new QueryResult.Unavailable<>("failure=not-built");
    }
}

package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultDefinition;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ResultDefinitions;

/**
 * Reference data's {@code referencedata.query-result-definitions-by-ids} for the save (004
 * contracts/consumed-apis.md, Reference data): {@code GET /result-definitions?on={date}&ids={id,id,…}}
 * as the submitter, with no correlation id, on the pipeline's timeouts and never retried here; the
 * result is classified by FR-034's query column ({@link PipelineQueryHttp}). Only the fields the draft
 * needs are read: each definition's {@code id} and {@code resultDefinitionGroup}, its prompts'
 * {@code id}, {@code reference}, {@code type}, {@code referenceDataKey} and {@code componentLabel},
 * and its child rules' ({@code resultDefinitionRules}) {@code childResultDefinitionId} and
 * {@code ruleType}. A 2xx with no {@code resultDefinitions} array, a definition, prompt or rule with no
 * id, or a prompt with no type, is unreadable. A
 * definition missing on the date is simply absent from the answer; the draft builder decides what that
 * means.
 */
public class ResultDefinitionsClient implements ResultDefinitions {

    /** The dependency's short name, for the log and the call hook. */
    public static final String DEPENDENCY = "referencedata";
    private static final String PATH = "/referencedata-query-api/query/api/rest/referencedata/result-definitions";
    private static final String TYPE = "application/vnd.referencedata.query-result-definitions-by-ids+json";
    private static final String ID = "id";

    private final PipelineQueryHttp http;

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
        this.http = new PipelineQueryHttp(baseUrl, connectTimeout, readTimeout, DEPENDENCY, "save", observer);
    }

    @Override
    public QueryResult<Map<UUID, ResultDefinition>> definitions(final List<UUID> ids, final LocalDate on,
                                                                final UUID submitterId) {
        final Map<String, String> query = new LinkedHashMap<>();
        query.put("on", on.toString());
        query.put("ids", ids.stream().map(UUID::toString).collect(Collectors.joining(",")));
        return http.get("referencedata.query-result-definitions-by-ids", http.uri(PATH, query), TYPE, submitterId,
                ResultDefinitionsClient::definitions);
    }

    private static Map<UUID, ResultDefinition> definitions(final JsonNode body) {
        final JsonNode definitions = body.get("resultDefinitions");
        if (!body.isObject() || definitions == null || !definitions.isArray()) {
            throw new UnreadableAnswerException();
        }
        return JsonFields.array(body, "resultDefinitions").stream()
                .map(ResultDefinitionsClient::definition)
                .collect(Collectors.toMap(ResultDefinition::id, definition -> definition, (first, second) -> first,
                        LinkedHashMap::new));
    }

    private static ResultDefinition definition(final JsonNode definition) {
        return new ResultDefinition(uuid(definition, ID),
                JsonFields.text(definition, "resultDefinitionGroup").orElse(null),
                array(definition, "prompts").stream().map(prompt -> new ResultDefinition.Prompt(uuid(prompt, ID),
                        text(prompt, "reference"), required(prompt, "type"), text(prompt, "referenceDataKey"),
                        text(prompt, "componentLabel"))).toList(),
                // Reference data's stored payload names the children's rules resultDefinitionRules; the
                // by-ids query returns that payload as stored, although its response schema omits the field.
                array(definition, "resultDefinitionRules").stream().map(rule -> new ResultDefinition.Child(
                        uuid(rule, "childResultDefinitionId"), text(rule, "ruleType"))).toList());
    }

    private static String text(final JsonNode node, final String field) {
        return JsonFields.text(node, field).orElse(null);
    }

    /** A field the draft cannot be written without: absent, null or blank is an unreadable answer. */
    private static String required(final JsonNode node, final String field) {
        return JsonFields.text(node, field).orElseThrow(UnreadableAnswerException::new);
    }

    /** A field absent or null is empty; present, it must be an array. */
    private static List<JsonNode> array(final JsonNode node, final String field) {
        final JsonNode value = node.get(field);
        if (value != null && !value.isNull() && !value.isArray()) {
            throw new UnreadableAnswerException();
        }
        return JsonFields.array(node, field);
    }

    private static UUID uuid(final JsonNode node, final String field) {
        return JsonFields.uuid(node, field).orElseThrow(UnreadableAnswerException::new);
    }
}

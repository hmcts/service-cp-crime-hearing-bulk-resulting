package uk.gov.hmcts.cp.bulkresulting.cp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CourtClerk;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareResultLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;

/**
 * The body of hearing's {@code share-days-results} (004 contracts/consumed-apis.md, Share line):
 * {@code courtClerk}, {@code version} and {@code resultLines}. Each line carries its ids, the template
 * line's result fields and prompts ({@code id}, {@code promptRef}, {@code label}, {@code value},
 * {@code welshValue}; nothing else), {@code orderedDate}, {@code sharedDate}, {@code delegatedPowers}
 * (the clerk, on the line only), {@code isComplete} and {@code isModified} true, {@code draftResult}
 * {@code "{}"} and {@code shadowListed} false. A field the stored template leaves out is left out,
 * as 003 stores it; {@code autoPopulateBooleanResult} is carried unchanged as a result definition id.
 */
public final class ShareBody {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private ShareBody() {
    }

    /**
     * Serialises the share's body.
     *
     * @param command the share
     * @return the JSON body
     */
    public static String json(final ShareCommand command) {
        final Map<String, Object> body = new LinkedHashMap<>();
        body.put("courtClerk", clerk(command.courtClerk()));
        body.put("version", command.version());
        body.put("resultLines", command.resultLines().stream().map(ShareBody::line).toList());
        return MAPPER.writeValueAsString(body);
    }

    private static Map<String, Object> line(final ShareResultLine line) {
        final TemplateLine result = line.result();
        final Map<String, Object> json = new LinkedHashMap<>();
        json.put("resultLineId", line.resultLineId().toString());
        json.put("childResultLineIds", line.childResultLineIds().stream().map(UUID::toString).toList());
        json.put("offenceId", line.offenceId().toString());
        json.put("defendantId", line.defendantId().toString());
        putIfPresent(json, "masterDefendantId", line.masterDefendantId());
        json.put("caseId", line.caseId().toString());
        putIfPresent(json, "resultDefinitionId", result.resultDefinitionId());
        putIfPresent(json, "shortCode", result.shortCode());
        putIfPresent(json, "resultLabel", result.resultLabel());
        putIfPresent(json, "level", result.level() == null ? null : result.level().name());
        putIfPresent(json, "category", result.category());
        putIfPresent(json, "nonStandaloneAncillaryResult", result.nonStandaloneAncillaryResult());
        putIfPresent(json, "autoPopulateBooleanResult", result.autoPopulateBooleanResult());
        json.put("prompts", prompts(result.prompts()));
        json.put("orderedDate", line.orderedDate().toString());
        json.put("sharedDate", line.sharedDate().toString());
        json.put("delegatedPowers", clerk(line.delegatedPowers()));
        json.put("isComplete", true);
        json.put("isModified", true);
        json.put("draftResult", "{}");
        json.put("shadowListed", false);
        return json;
    }

    private static List<Map<String, Object>> prompts(final List<TemplatePrompt> prompts) {
        return prompts.stream().map(prompt -> {
            final Map<String, Object> json = new LinkedHashMap<>();
            putIfPresent(json, "id", prompt.id());
            putIfPresent(json, "promptRef", prompt.promptRef());
            putIfPresent(json, "label", prompt.label());
            putIfPresent(json, "value", prompt.value());
            putIfPresent(json, "welshValue", prompt.welshValue());
            return json;
        }).toList();
    }

    private static Map<String, Object> clerk(final CourtClerk clerk) {
        final Map<String, Object> json = new LinkedHashMap<>();
        json.put("userId", clerk.userId().toString());
        json.put("firstName", clerk.firstName());
        json.put("lastName", clerk.lastName());
        return json;
    }

    private static void putIfPresent(final Map<String, Object> json, final String field, final Object value) {
        if (value != null) {
            json.put(field, value instanceof UUID id ? id.toString() : value);
        }
    }
}

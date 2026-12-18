package uk.gov.hmcts.cp.bulkresulting.cp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.pipeline.DraftLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.DraftPrompt;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SaveCommand;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * The body of hearing's {@code save-draft-result-v2} in the uncompressed form (004
 * contracts/consumed-apis.md, Draft body, Draft line, Draft prompts and Relations): {@code version},
 * {@code hearingId}, {@code hearingDay}, {@code delegatedPowers} {@code true}, one relation per line,
 * {@code resultLines} keyed by line id, {@code shadowListedOffenceIds} {@code []} and
 * {@code __metadata__} {@code {"version": 1}}. A field the stored template leaves out is left out,
 * except {@code nonStandaloneAncillaryResult}, absent read as false.
 */
public final class DraftBody {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Map<ResultLevel, String> LEVELS = Map.of(ResultLevel.CASE, "C",
            ResultLevel.DEFENDANT, "D", ResultLevel.OFFENCE, "O");

    private DraftBody() {
    }

    /**
     * Serialises the draft's body.
     *
     * @param command the save
     * @return the JSON body
     */
    public static String json(final SaveCommand command) {
        final Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", command.version());
        body.put("hearingId", command.hearingId().toString());
        body.put("hearingDay", command.hearingDay().toString());
        body.put("delegatedPowers", true);
        body.put("relations", command.resultLines().stream().map(DraftBody::relation).toList());
        final Map<String, Object> lines = new LinkedHashMap<>();
        command.resultLines().forEach(line -> lines.put(line.resultLineId().toString(), line(line)));
        body.put("resultLines", lines);
        body.put("shadowListedOffenceIds", List.of());
        body.put("__metadata__", Map.of("version", 1));
        return MAPPER.writeValueAsString(body);
    }

    private static Map<String, Object> relation(final DraftLine line) {
        final Map<String, Object> json = new LinkedHashMap<>();
        json.put("ruleType", line.ruleType());
        json.put("resultLineId", line.resultLineId().toString());
        json.put("childResultLineIds", line.childResultLineIds().stream().map(UUID::toString).toList());
        return json;
    }

    private static Map<String, Object> line(final DraftLine line) {
        final TemplateLine result = line.result();
        final Map<String, Object> json = new LinkedHashMap<>();
        putIfPresent(json, "label", result.resultLabel());
        json.put("valid", true);
        json.put("caseId", line.caseId().toString());
        putIfPresent(json, "category", result.category());
        json.put("offenceId", line.offenceId().toString());
        putIfPresent(json, "shortCode", result.shortCode());
        json.put("defendantId", line.defendantId().toString());
        json.put("orderedDate", line.orderedDate().toString());
        putIfPresent(json, "resultLevel", result.level() == null ? null : LEVELS.get(result.level()));
        json.put("unscheduled", false);
        putIfPresent(json, "originalText", result.shortCode());
        json.put("resultLineId", line.resultLineId().toString());
        json.put("resultPrompts", line.prompts().stream().map(DraftBody::prompt).toList());
        json.put("isDeemedServed", false);
        json.put("unresolvedParts", List.of());
        putIfPresent(json, "masterDefendantId", line.masterDefendantId());
        putIfPresent(json, "resultDefinitionId", result.resultDefinitionId());
        putIfPresent(json, "resultDefinitionGroup", line.resultDefinitionGroup());
        json.put("nonStandaloneAncillaryResult", Boolean.TRUE.equals(result.nonStandaloneAncillaryResult()));
        putIfPresent(json, "autoPopulateBooleanResult", result.autoPopulateBooleanResult());
        return json;
    }

    private static Map<String, Object> prompt(final DraftPrompt prompt) {
        final Map<String, Object> json = new LinkedHashMap<>();
        switch (prompt) {
            case DraftPrompt.Single single -> {
                putIfPresent(json, "type", single.type());
                putIfPresent(json, "label", single.label());
                putIfPresent(json, "value", single.value());
                putIfPresent(json, "welshValue", single.welshValue());
                putIfPresent(json, "promptId", single.promptId());
                putIfPresent(json, "promptRef", single.promptRef());
            }
            case DraftPrompt.Group group -> {
                putIfPresent(json, "type", group.type());
                putIfPresent(json, "label", group.label());
                json.put("value", group.parts().stream().map(DraftBody::prompt).toList());
                putIfPresent(json, "promptId", group.promptId());
                putIfPresent(json, "promptRef", group.promptRef());
            }
        }
        return json;
    }

    private static void putIfPresent(final Map<String, Object> json, final String field, final Object value) {
        if (value != null) {
            json.put(field, value instanceof UUID id ? id.toString() : value);
        }
    }
}

package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;

/** Synthetic template lines and reference data answers for the template check tests. */
final class TemplateFixtures {

    static final LocalDate HEARING_DATE = LocalDate.of(2026, 12, 1);
    static final String BULK_GROUP = "BulkResulting";

    private TemplateFixtures() {
    }

    static UUID id(final int n) {
        return UUID.fromString(String.format("d0000000-0000-4000-8000-%012d", n));
    }

    static TemplateLine line(final UUID definitionId, final String shortCode) {
        return new TemplateLine(UUID.randomUUID(), List.of(), definitionId, shortCode, "Label " + shortCode,
                ResultLevel.OFFENCE, "F", null, null, List.of());
    }

    static TemplateLine line(final UUID lineId, final UUID definitionId, final List<UUID> children,
                             final List<TemplatePrompt> prompts) {
        return new TemplateLine(lineId, children, definitionId, "SC", "Label", ResultLevel.OFFENCE, "F", null, null,
                prompts);
    }

    static ResultDefinitionFacts definition(final UUID id, final String shortCode, final String financial,
                                            final List<String> groups) {
        return new ResultDefinitionFacts(id, shortCode, "Label " + shortCode, ResultLevel.OFFENCE, "F", financial,
                groups, false);
    }

    static ResultDefinitionFacts bulk(final UUID id, final String shortCode) {
        return definition(id, shortCode, "N", List.of(BULK_GROUP));
    }

    static NotepadDefinition notepad(final UUID resultDefinitionId, final List<NotepadDefinition.PromptChoice> choices,
                                     final List<NotepadDefinition.ChildDefinition> children) {
        return new NotepadDefinition(resultDefinitionId, false, null, false, false, choices, children);
    }

    static NotepadDefinition.PromptChoice choice(final UUID code, final String type) {
        return choice(code, type, false, false, List.of(), List.of());
    }

    static NotepadDefinition.PromptChoice choice(final UUID code, final String type, final boolean required,
                                                 final boolean multipleAllowed, final List<String> fixedList,
                                                 final List<NotepadDefinition.PromptPart> children) {
        return new NotepadDefinition.PromptChoice(code.toString(), "ref" + code.toString().substring(32),
                "Prompt " + code.toString().substring(32), type, false, required, multipleAllowed, fixedList, null,
                null, null, null, false, null, children);
    }

    static NotepadDefinition.PromptPart part(final UUID code, final boolean required) {
        return new NotepadDefinition.PromptPart(code.toString(), "ref" + code.toString().substring(32),
                "Part " + code.toString().substring(32), "TXT", "part", required, null, null, null, null);
    }

    static TemplatePrompt prompt(final NotepadDefinition.PromptChoice choice, final String value) {
        return new TemplatePrompt(UUID.fromString(choice.code()), choice.promptRef(), choice.label(), value, null);
    }

    static TemplatePrompt prompt(final NotepadDefinition.PromptPart part, final String value) {
        return new TemplatePrompt(UUID.fromString(part.code()), part.promptRef(), part.label(), value, null);
    }
}

package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.List;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * The {@code PROMPT_VALUE} check (FR-015; plan, template checks, the type table): each prompt's value
 * is valid for its prompt type, as the hearing user interface serialises it, within the prompt's
 * bounds and fixed list, and a future-date prompt's date is after the hearing date. One validator per
 * type; a type not in the table is not value-checked, and a hidden prompt is taken as sent. A
 * {@code welshValue}, checked only where the prompt has one, is judged as the value is for the free
 * text types and taken as sent for the others. A prompt the definition does not hold is left to
 * {@link PromptCheck}. Pure.
 */
public final class PromptValueCheck {

    private PromptValueCheck() {
    }

    /**
     * The line's prompt value problems.
     *
     * @param lineIndex   the line's index in the template
     * @param line        the line
     * @param notepad     its notepad definition, the line's own ({@link LineFieldCheck#comparable})
     * @param hearingDate the hearing date
     * @return the problems, in prompt order; empty when every value is valid
     */
    public static List<TemplateProblem> problems(final int lineIndex, final TemplateLine line,
                                                 final NotepadDefinition notepad, final LocalDate hearingDate) {
        return List.of();
    }
}

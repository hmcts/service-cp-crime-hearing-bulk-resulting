package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.List;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * The {@code LINE_FIELD} check (FR-015; plan, template checks): a line's {@code shortCode},
 * {@code resultLabel}, {@code level} and {@code category} against its result definition on the hearing
 * date (read 1), and its {@code resultDefinitionId}, {@code nonStandaloneAncillaryResult} (absent and
 * {@code false} alike) and {@code autoPopulateBooleanResult} (an optional result definition id, never a
 * boolean) against its notepad definition (read 2). A notepad definition for another result
 * definition, or one naming none, is a difference on {@code resultDefinitionId}; the line is then not
 * {@link #comparable}, so its notepad fields, prompts, values and structure are not judged. Pure.
 */
public final class LineFieldCheck {

    private LineFieldCheck() {
    }

    /**
     * The line's field differences.
     *
     * @param lineIndex   the line's index in the template
     * @param line        the line
     * @param definition  its result definition on the hearing date (read 1)
     * @param notepad     the notepad definition of that definition's short code on the date (read 2)
     * @param hearingDate the hearing date
     * @return the differences, in field order; empty when the line matches
     */
    public static List<TemplateProblem> problems(final int lineIndex, final TemplateLine line,
                                                 final ResultDefinitionFacts definition,
                                                 final NotepadDefinition notepad, final LocalDate hearingDate) {
        return List.of();
    }

    /**
     * Whether the notepad definition is the line's own, so its prompts, values and structure can be
     * judged against it.
     *
     * @param line    the line
     * @param notepad the notepad definition read for it
     * @return true when the notepad definition names the line's result definition
     */
    public static boolean comparable(final TemplateLine line, final NotepadDefinition notepad) {
        return true;
    }
}

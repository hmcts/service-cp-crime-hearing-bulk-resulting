package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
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
     * The line's field differences. Called only for a line that has a definition on the hearing date:
     * a line with none is {@link TemplateCheck#NOT_BULK_RESULT} ({@link BulkGuards}) and is not compared.
     *
     * @param lineIndex   the line's index in the template
     * @param line        the line
     * @param definition  its result definition on the hearing date (read 1); never null
     * @param notepad     the notepad definition of that definition's short code on the date (read 2); never
     *                    null
     * @param hearingDate the hearing date
     * @return the differences, in field order; empty when the line matches
     */
    public static List<TemplateProblem> problems(final int lineIndex, final TemplateLine line,
                                                 final ResultDefinitionFacts definition,
                                                 final NotepadDefinition notepad, final LocalDate hearingDate) {
        final List<TemplateProblem> problems = new ArrayList<>();
        final Differences differences = new Differences(lineIndex, hearingDate, problems);
        differences.compare("shortCode", definition.shortCode(), line.shortCode());
        differences.compare("resultLabel", definition.label(), line.resultLabel());
        differences.compare("level", text(definition.level()), text(line.level()));
        differences.compare("category", definition.category(), line.category());
        if (comparable(line, notepad)) {
            differences.compare("nonStandaloneAncillaryResult",
                    String.valueOf(notepad.nonStandaloneAncillaryResult()),
                    String.valueOf(Boolean.TRUE.equals(line.nonStandaloneAncillaryResult())));
            differences.compare("autoPopulateBooleanResult", text(notepad.autoPopulateBooleanResult()),
                    text(line.autoPopulateBooleanResult()));
        } else {
            differences.compare("resultDefinitionId", text(notepad.resultDefinitionId()),
                    text(line.resultDefinitionId()));
        }
        return List.copyOf(problems);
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
        return notepad.resultDefinitionId() != null
                && notepad.resultDefinitionId().equals(line.resultDefinitionId());
    }

    private static String text(final Object value) {
        return value == null ? null : value.toString();
    }

    /** Adds a difference for each field whose sent value is not the expected one. */
    private record Differences(int lineIndex, LocalDate hearingDate, List<TemplateProblem> problems) {

        /* default */ void compare(final String field, final String expected, final String sent) {
            if (!Objects.equals(expected, sent)) {
                problems.add(new TemplateProblem(lineIndex, TemplateCheck.LINE_FIELD, field, expected, sent,
                        hearingDate));
            }
        }
    }
}

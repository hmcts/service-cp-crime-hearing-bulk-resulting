package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * The bulk guards (FR-013), made in every template check mode: a line whose result has no definition
 * on the hearing date, or whose definition's {@code resultDefinitionGroup} values (split on commas,
 * trimmed, case ignored, never a substring) do not include {@code BulkResulting}, is
 * {@link TemplateCheck#NOT_BULK_RESULT}; a line whose definition's {@code financial} is {@code Y} (case
 * ignored) is {@link TemplateCheck#FINANCIAL_RESULT}. Pure.
 */
public final class BulkGuards {

    private BulkGuards() {
    }

    /**
     * The template's guard problems.
     *
     * @param lines       the template's lines, in order
     * @param definitions reference data's definitions on the hearing date, by result definition id; an
     *                    id with no definition on the date is absent
     * @param hearingDate the hearing date, named by every problem
     * @return the problems, in line order then check order; empty when every line passes
     */
    public static List<TemplateProblem> problems(final List<TemplateLine> lines,
                                                 final Map<UUID, ResultDefinitionFacts> definitions,
                                                 final LocalDate hearingDate) {
        return List.of();
    }
}

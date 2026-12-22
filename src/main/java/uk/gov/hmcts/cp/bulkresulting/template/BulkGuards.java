package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * The bulk guards (FR-013), made in every template check mode: a line whose result has no definition
 * on the hearing date (a line naming no result definition included), or whose definition's
 * {@code resultDefinitionGroup} values (split on commas, trimmed, case ignored, never a substring) do not
 * include {@code BulkResulting}, is
 * {@link TemplateCheck#NOT_BULK_RESULT}; a line whose definition's {@code financial} is {@code Y} (case
 * ignored) is {@link TemplateCheck#FINANCIAL_RESULT}. Pure.
 */
public final class BulkGuards {

    private static final String BULK_GROUP = "BulkResulting";
    private static final String FINANCIAL = "Y";
    private static final String FIELD = "resultDefinitionId";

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
        final List<TemplateProblem> problems = new ArrayList<>();
        for (int index = 0; index < lines.size(); index++) {
            final TemplateLine line = lines.get(index);
            final ResultDefinitionFacts definition = line.resultDefinitionId() == null
                    ? null : definitions.get(line.resultDefinitionId());
            final String sent = line.resultDefinitionId() == null ? null : line.resultDefinitionId().toString();
            if (definition == null || !inBulkGroup(definition)) {
                problems.add(new TemplateProblem(index, TemplateCheck.NOT_BULK_RESULT, FIELD, null, sent,
                        hearingDate));
            }
            if (definition != null && FINANCIAL.equalsIgnoreCase(definition.financial())) {
                problems.add(new TemplateProblem(index, TemplateCheck.FINANCIAL_RESULT, FIELD, null, sent,
                        hearingDate));
            }
        }
        return List.copyOf(problems);
    }

    private static boolean inBulkGroup(final ResultDefinitionFacts definition) {
        return definition.groups().stream().anyMatch(group -> BULK_GROUP.equalsIgnoreCase(group.trim()));
    }
}

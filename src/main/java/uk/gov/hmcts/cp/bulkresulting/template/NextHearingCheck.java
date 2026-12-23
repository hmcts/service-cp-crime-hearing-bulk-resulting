package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * The next-hearing check (FR-014): a line whose sent short code, or whose definition's short code on
 * the hearing date, is {@code AECB}, {@code NEXH}, {@code NHMC} or {@code NHCCS} (case ignored) is a
 * {@link TemplateCheck#NEXT_HEARING_RESULT} problem, refused in every mode as
 * {@code AECB_NOT_SUPPORTED}. Pure.
 */
public final class NextHearingCheck {

    private static final Set<String> NEXT_HEARING_CODES = Set.of("AECB", "NEXH", "NHMC", "NHCCS");
    private static final String FIELD = "shortCode";

    private NextHearingCheck() {
    }

    /**
     * The template's next-hearing lines.
     *
     * @param lines       the template's lines, in order
     * @param definitions reference data's definitions on the hearing date, by result definition id; an
     *                    id with no definition on the date is absent; a line naming no result
     *                    definition is judged by its sent short code alone
     * @param hearingDate the hearing date
     * @return one problem per next-hearing line, in line order; empty when there is none
     */
    public static List<TemplateProblem> problems(final List<TemplateLine> lines,
                                                 final Map<UUID, ResultDefinitionFacts> definitions,
                                                 final LocalDate hearingDate) {
        final List<TemplateProblem> problems = new ArrayList<>();
        for (int index = 0; index < lines.size(); index++) {
            final TemplateLine line = lines.get(index);
            final ResultDefinitionFacts definition = line.resultDefinitionId() == null
                    ? null : definitions.get(line.resultDefinitionId());
            final String defined = definition == null ? null : definition.shortCode();
            if (isNextHearing(line.shortCode()) || isNextHearing(defined)) {
                problems.add(new TemplateProblem(index, TemplateCheck.NEXT_HEARING_RESULT, FIELD, defined,
                        line.shortCode(), hearingDate));
            }
        }
        return List.copyOf(problems);
    }

    private static boolean isNextHearing(final String shortCode) {
        return shortCode != null && NEXT_HEARING_CODES.contains(shortCode.toUpperCase(Locale.ROOT));
    }
}

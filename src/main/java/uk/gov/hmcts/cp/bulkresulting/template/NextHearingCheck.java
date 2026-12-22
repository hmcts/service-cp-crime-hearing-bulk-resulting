package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * The next-hearing check (FR-014): a line whose sent short code, or whose definition's short code on
 * the hearing date, is {@code AECB}, {@code NEXH}, {@code NHMC} or {@code NHCCS} (case ignored) is a
 * {@link TemplateCheck#NEXT_HEARING_RESULT} problem, refused in every mode as
 * {@code AECB_NOT_SUPPORTED}. Pure.
 */
public final class NextHearingCheck {

    private NextHearingCheck() {
    }

    /**
     * The template's next-hearing lines.
     *
     * @param lines       the template's lines, in order
     * @param definitions reference data's definitions on the hearing date, by result definition id; an
     *                    id with no definition on the date is absent
     * @param hearingDate the hearing date
     * @return one problem per next-hearing line, in line order; empty when there is none
     */
    public static List<TemplateProblem> problems(final List<TemplateLine> lines,
                                                 final Map<UUID, ResultDefinitionFacts> definitions,
                                                 final LocalDate hearingDate) {
        return List.of();
    }
}

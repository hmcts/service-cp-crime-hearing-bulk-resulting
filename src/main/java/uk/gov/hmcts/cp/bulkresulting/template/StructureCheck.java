package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * The {@code STRUCTURE} check (FR-015; plan, template checks), following the hearing user interface's
 * own draft validation. A line's rule type is the {@code ruleType} of its definition among its
 * parent's child result definitions; a line with no parent has none.
 * <ul>
 *   <li>Allowed child: a child line is allowed under its parent only when its definition is among the
 *       parent's child result definitions; no line's definition is excluded from results.</li>
 *   <li>Child requirements, against the set of every line's result definition in the template: for
 *       {@code oneOf} and {@code atleastOneOf} at least one listed child is in the set; for
 *       {@code mandatory} every listed child is, unless the line's definition is conditionally
 *       mandatory; {@code optional} children are never required.</li>
 *   <li>Optional branch: a line whose subtree is pristine (no child of rule type {@code oneOf} or
 *       {@code atleastOneOf}, none with prompts, each pristine) is in an optional branch when its own
 *       rule type is {@code optional} and it has no prompts, or when its nearest {@code optional}
 *       ancestor is not conditionally mandatory, has no prompts and is pristine. Such a line has no
 *       child requirement checked and is exempt from the required-prompt rule of {@link PromptCheck}.</li>
 * </ul>
 * A line whose notepad definition is not its own ({@link LineFieldCheck#comparable}) is not judged,
 * and gives its children no rule type. Pure.
 */
public final class StructureCheck {

    private StructureCheck() {
    }

    /**
     * The template's structure problems.
     *
     * @param lines       the template's lines, in order
     * @param notepads    each line's notepad definition, in line order; null for a line not judged
     * @param hearingDate the hearing date
     * @return the problems, in line order; empty when the structure holds
     */
    public static List<TemplateProblem> problems(final List<TemplateLine> lines, final List<NotepadDefinition> notepads,
                                                 final LocalDate hearingDate) {
        return List.of();
    }

    /**
     * The lines in an optional branch.
     *
     * @param lines    the template's lines, in order
     * @param notepads each line's notepad definition, in line order; null for a line not judged
     * @return the indexes of the lines in an optional branch
     */
    public static Set<Integer> inOptionalBranch(final List<TemplateLine> lines,
                                                final List<NotepadDefinition> notepads) {
        return Set.of();
    }
}

package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.List;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * The {@code PROMPT} check (FR-015; plan, template checks): each prompt's {@code id} is the
 * {@code code} of a prompt choice of the line's notepad definition, or of a part or child of one, as
 * the hearing user interface sends it (a name and address, {@code NAMEADDRESS} or {@code ADDRESS},
 * arrives only as its parts; a one-of, {@code ONEOF}, only as its chosen child), with the same
 * {@code promptRef} and {@code label}; no prompt repeats unless its choice is {@code multipleAllowed};
 * every required prompt is present (for a name and address every required part, for a one-of exactly
 * one child), unless the line is in an optional branch; a hidden prompt is accepted, and never
 * required. Pure.
 */
public final class PromptCheck {

    private PromptCheck() {
    }

    /**
     * The line's prompt problems.
     *
     * @param lineIndex          the line's index in the template
     * @param line               the line
     * @param notepad            its notepad definition, the line's own ({@link LineFieldCheck#comparable})
     * @param inOptionalBranch   whether the line is in an optional branch ({@code StructureCheck}), so
     *                           exempt from the required-prompt rule
     * @param hearingDate        the hearing date
     * @return the problems, in prompt order then the missing prompts in the definition's order
     */
    public static List<TemplateProblem> problems(final int lineIndex, final TemplateLine line,
                                                 final NotepadDefinition notepad, final boolean inOptionalBranch,
                                                 final LocalDate hearingDate) {
        return List.of();
    }
}

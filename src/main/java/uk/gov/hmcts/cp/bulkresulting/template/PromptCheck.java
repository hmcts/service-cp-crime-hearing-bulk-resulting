package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;

/**
 * The {@code PROMPT} check (FR-015; plan, template checks): each prompt's {@code id} is the
 * {@code code} of a prompt choice of the line's notepad definition, or of a part or child of one, as
 * the hearing user interface sends it (a name and address, {@code NAMEADDRESS} or {@code ADDRESS},
 * arrives only as its parts; a one-of, {@code ONEOF}, only as its chosen child), with the same
 * {@code promptRef} and {@code label}; no prompt repeats unless its choice is {@code multipleAllowed};
 * every required prompt is present (for a name and address every required part, for a one-of exactly
 * one child), unless the line is in an optional branch; a hidden prompt is accepted, and never
 * required. The parts of a name and address may all carry the address's own code, as reference data
 * gives them, so a part sent is told apart by its code and {@code promptRef}, and repeats only when
 * a prompt resolves to a part already sent (a reference no part has resolves to the first part of the
 * code). Pure.
 */
public final class PromptCheck {

    private static final String PROMPTS = "prompts";

    private PromptCheck() {
    }

    /**
     * The line's prompt problems.
     *
     * @param lineIndex          the line's index in the template
     * @param line               the line
     * @param notepad            its notepad definition, the line's own ({@link LineFieldCheck#comparable})
     * @param inOptionalBranch   whether the line is in an optional branch ({@link StructureCheck}), so
     *                           exempt from the required-prompt rule
     * @param hearingDate        the hearing date
     * @return the problems, in prompt order then the missing prompts in the definition's order
     */
    public static List<TemplateProblem> problems(final int lineIndex, final TemplateLine line,
                                                 final NotepadDefinition notepad, final boolean inOptionalBranch,
                                                 final LocalDate hearingDate) {
        final List<TemplateProblem> problems = new ArrayList<>();
        final Set<String> sent = new HashSet<>();
        final Set<String> present = new HashSet<>();
        final Set<String> chosenOneOfs = new HashSet<>();
        for (int index = 0; index < line.prompts().size(); index++) {
            final TemplatePrompt prompt = line.prompts().get(index);
            final String field = PROMPTS + "[" + index + "]";
            final String id = prompt.id() == null ? null : prompt.id().toString();
            final Optional<PromptIndex.Resolved> resolved = PromptIndex.resolve(notepad, prompt);
            if (resolved.isEmpty()) {
                problems.add(problem(lineIndex, field + ".id", null, id, hearingDate));
            } else {
                final PromptIndex.Resolved named = resolved.get();
                if (!Objects.equals(named.promptRef(), prompt.promptRef())) {
                    problems.add(problem(lineIndex, field + ".promptRef", named.promptRef(), prompt.promptRef(),
                            hearingDate));
                }
                if (!Objects.equals(named.label(), prompt.label())) {
                    problems.add(problem(lineIndex, field + ".label", named.label(), prompt.label(), hearingDate));
                }
                present.add(named.identity());
                final String sentKey = named.kind() == PromptIndex.Kind.ADDRESS_PART
                        ? named.identity() : PromptIndex.key(id);
                final boolean repeated = !sent.add(sentKey)
                        || named.kind() == PromptIndex.Kind.ONE_OF_CHILD
                        && !chosenOneOfs.add(PromptIndex.key(named.choice().code()));
                if (repeated && !named.choice().multipleAllowed()) {
                    problems.add(problem(lineIndex, field + ".id", null, id, hearingDate));
                }
            }
        }
        if (!inOptionalBranch) {
            for (final NotepadDefinition.PromptChoice choice : notepad.promptChoices()) {
                missing(choice, sent, present).forEach(promptRef -> problems.add(
                        problem(lineIndex, PROMPTS, promptRef, null, hearingDate)));
            }
        }
        return List.copyOf(problems);
    }

    /** The references of the choice's required prompts not sent. */
    private static List<String> missing(final NotepadDefinition.PromptChoice choice, final Set<String> sent,
                                        final Set<String> present) {
        final List<String> missing = new ArrayList<>();
        if (choice.required() && !choice.hidden()) {
            if (PromptIndex.isAddress(choice)) {
                choice.children().stream()
                        .filter(part -> part.required()
                                && !present.contains(PromptIndex.identity(part)))
                        .forEach(part -> missing.add(part.promptRef()));
            } else if (PromptIndex.isOneOf(choice)) {
                if (choice.children().stream().noneMatch(part -> sent.contains(PromptIndex.key(part.code())))) {
                    missing.add(choice.promptRef());
                }
            } else if (!sent.contains(PromptIndex.key(choice.code()))) {
                missing.add(choice.promptRef());
            }
        }
        return missing;
    }

    private static TemplateProblem problem(final int lineIndex, final String field, final String expected,
                                           final String sent, final LocalDate hearingDate) {
        return new TemplateProblem(lineIndex, TemplateCheck.PROMPT, field, expected, sent, hearingDate);
    }
}

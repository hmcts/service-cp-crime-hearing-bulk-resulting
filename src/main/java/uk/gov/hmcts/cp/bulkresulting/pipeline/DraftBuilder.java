package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;

/**
 * Builds the draft's lines (FR-025; plan.md, Draft body; contracts/consumed-apis.md, Draft line, Draft
 * prompts and Relations): for every offence of every defendant of every case read, in hearing's order,
 * one copy of each template line, in template order, with the share's line id ({@link ResultLineIds}),
 * its children remapped to this batch's line ids on the same offence, its rule type ({@code standalone}
 * for a line no template line names as a child, else the child's rule type in its parent's
 * definition), the definition's group and its prompts in the draft's typed form. Each line's definition
 * is reference data's notepad answer for its short code, the answer the hearing user interface builds
 * its form from. Each template prompt is matched by {@code promptRef} to a prompt choice's
 * {@code promptRef} and typed as the form types it ({@code HIDDEN} for a hidden choice, else the
 * choice's component type, else its type); the parts of a name and
 * address ({@code NAMEADDRESS}, {@code ADDRESS}) match the choice's children and are grouped under the
 * choice at the first part's place. A short code with no definition on the date, or one whose
 * definition is not the template line's, a prompt with no prompt choice, a prompt of a one-of
 * ({@code ONEOF}, 008), a part of a hidden name and address choice (Manage Hearing never groups a hidden
 * choice) or a child's rule type missing makes the template undraftable: nothing is guessed. A link that names no template line is a fault, as for the share. Pure.
 */
public final class DraftBuilder {

    private static final String STANDALONE = "standalone";
    private static final String PART_TYPE = "TXT";

    private DraftBuilder() {
    }

    /**
     * The draft's lines, or why the template cannot be drafted.
     *
     * @param row         the hearing row
     * @param targets     the ids read, in hearing's order
     * @param template    the batch's stored template, in order
     * @param definitions reference data's notepad definitions on the hearing date, by the template's short
     *                    code; a short code with no definition is absent
     * @param orderedDate the batch's hearing date
     * @return the lines, or the reason
     */
    public static Outcome lines(final HearingRowRef row, final ReadTargets targets, final List<TemplateLine> template,
                                final Map<String, ResultDefinition> definitions, final LocalDate orderedDate) {
        final List<List<Integer>> childIndexes = template.stream().map(line -> childIndexes(template, line)).toList();
        // A missing or mismatched definition is the root cause wherever its line sits, so it is looked for first.
        final Optional<String> failure = template.stream()
                .map(line -> definitionFailure(line, definitions))
                .flatMap(Optional::stream)
                .findFirst()
                .or(() -> IntStream.range(0, template.size())
                        .mapToObj(index -> failure(template, childIndexes, definitions, index))
                        .flatMap(Optional::stream)
                        .findFirst());
        return failure.<Outcome>map(Undraftable::new).orElseGet(() -> new Built(copies(row, targets, template,
                childIndexes, IntStream.range(0, template.size())
                        .mapToObj(index -> shape(template, childIndexes, definitions, index)).toList(),
                orderedDate)));
    }

    /** Why a line has no definition to draft from: none for its short code, or another definition's. */
    private static Optional<String> definitionFailure(final TemplateLine line,
                                                      final Map<String, ResultDefinition> definitions) {
        final ResultDefinition definition = definitions.get(line.shortCode());
        final String failure;
        if (definition == null) {
            failure = "failure=definition-missing";
        } else if (definition.id().equals(line.resultDefinitionId())) {
            failure = null;
        } else {
            failure = "failure=definition-mismatch";
        }
        return Optional.ofNullable(failure);
    }

    /** Why one template line cannot be drafted, if it cannot; every line's definition is its own. */
    private static Optional<String> failure(final List<TemplateLine> template, final List<List<Integer>> childIndexes,
                                            final Map<String, ResultDefinition> definitions, final int index) {
        final ResultDefinition definition = definitions.get(template.get(index).shortCode());
        final List<Optional<Match>> matched = matches(template.get(index).prompts(), definition);
        final String failure;
        if (matched.stream().anyMatch(Optional::isEmpty)) {
            failure = "failure=definition-prompt-missing";
        } else if (matched.stream().anyMatch(found -> found.orElseThrow().choice().isOneOf())) {
            failure = "failure=one-of-prompt";
        } else if (matched.stream().map(Optional::orElseThrow).map(Match::choice)
                .anyMatch(choice -> choice.hidden() && choice.isNameAndAddress())) {
            // Manage Hearing never builds a hidden choice as a name and address group, so none is guessed.
            failure = "failure=hidden-address-prompt";
        } else if (ruleType(template, childIndexes, definitions, index).isEmpty()) {
            failure = "failure=child-rule-missing";
        } else {
            failure = null;
        }
        return Optional.ofNullable(failure);
    }

    /** What every copy of one template line shares, once the line is known to be draftable. */
    private static Shape shape(final List<TemplateLine> template, final List<List<Integer>> childIndexes,
                               final Map<String, ResultDefinition> definitions, final int index) {
        final ResultDefinition definition = definitions.get(template.get(index).shortCode());
        final List<TemplatePrompt> prompts = template.get(index).prompts();
        return new Shape(ruleType(template, childIndexes, definitions, index).orElseThrow(),
                definition.resultDefinitionGroup(), prompts(prompts, matches(prompts, definition).stream()
                        .map(Optional::orElseThrow).toList()));
    }

    private static List<DraftLine> copies(final HearingRowRef row, final ReadTargets targets,
                                          final List<TemplateLine> template, final List<List<Integer>> childIndexes,
                                          final List<Shape> shapes, final LocalDate orderedDate) {
        return targets.cases().stream().flatMap(caseTargets -> caseTargets.defendants().stream()
                .flatMap(defendant -> defendant.offenceIds().stream()
                        .flatMap(offenceId -> IntStream.range(0, template.size()).mapToObj(index -> new DraftLine(
                                ResultLineIds.lineId(row.bulkId(), row.hearingId(), offenceId, index),
                                childIndexes.get(index).stream().map(child -> ResultLineIds.lineId(row.bulkId(),
                                        row.hearingId(), offenceId, child)).toList(),
                                shapes.get(index).ruleType(), caseTargets.caseId(), defendant.defendantId(),
                                defendant.masterDefendantId(), offenceId, template.get(index), shapes.get(index).group(),
                                shapes.get(index).prompts(), orderedDate)))))
                .toList();
    }

    /** {@code standalone} with no parent; else the child's rule type in its first parent's definition. */
    private static Optional<String> ruleType(final List<TemplateLine> template, final List<List<Integer>> childIndexes,
                                             final Map<String, ResultDefinition> definitions, final int index) {
        final Optional<Integer> parent = IntStream.range(0, template.size())
                .filter(candidate -> childIndexes.get(candidate).contains(index)).boxed().findFirst();
        return parent.isEmpty() ? Optional.of(STANDALONE)
                : Optional.ofNullable(definitions.get(template.get(parent.get()).shortCode()))
                .flatMap(definition -> definition.children().stream()
                        .filter(child -> template.get(index).resultDefinitionId()
                                .equals(child.childResultDefinitionId()))
                        .map(ResultDefinition.Child::ruleType)
                        .filter(rule -> rule != null && !rule.isBlank())
                        .findFirst());
    }

    /** Each template prompt's prompt choice, in template order; empty where none matches. */
    private static List<Optional<Match>> matches(final List<TemplatePrompt> prompts,
                                                 final ResultDefinition definition) {
        return prompts.stream().map(prompt -> match(definition, prompt)).toList();
    }

    /**
     * The first prompt choice a template prompt belongs to: a name and address by one of its parts, a
     * one-of by itself or one of its alternatives, any other choice by its own reference.
     */
    private static Optional<Match> match(final ResultDefinition definition, final TemplatePrompt prompt) {
        final String ref = prompt.promptRef();
        return ref == null ? Optional.empty() : IntStream.range(0, definition.promptChoices().size())
                .mapToObj(index -> new Match(index, definition.promptChoices().get(index)))
                .filter(candidate -> {
                    final ResultDefinition.PromptChoice choice = candidate.choice();
                    final boolean own = ref.equals(choice.promptRef());
                    final boolean child = choice.childRefs().contains(ref);
                    final boolean matches;
                    if (choice.isNameAndAddress()) {
                        matches = child;
                    } else if (choice.isOneOf()) {
                        matches = own || child;
                    } else {
                        matches = own;
                    }
                    return matches;
                })
                .findFirst();
    }

    /** The prompts in template order, a name and address's parts grouped at the first part's place. */
    private static List<DraftPrompt> prompts(final List<TemplatePrompt> prompts, final List<Match> matched) {
        return IntStream.range(0, prompts.size()).boxed()
                .collect(Collectors.groupingBy(index -> slot(matched.get(index), index),
                        LinkedHashMap::new, Collectors.toList()))
                .values().stream()
                .map(indexes -> toPrompt(prompts, matched, indexes))
                .toList();
    }

    /** A part's place is its choice's; every other prompt has a place of its own. */
    private static String slot(final Match found, final int index) {
        return found.choice().isNameAndAddress() ? "choice:" + found.index() : "prompt:" + index;
    }

    private static DraftPrompt toPrompt(final List<TemplatePrompt> prompts, final List<Match> matched,
                                        final List<Integer> indexes) {
        final ResultDefinition.PromptChoice choice = matched.get(indexes.getFirst()).choice();
        return choice.isNameAndAddress()
                ? new DraftPrompt.Group(choice.type(), choice.label(),
                        indexes.stream().map(index -> single(PART_TYPE, prompts.get(index))).toList(), choice.code(),
                        choice.promptRef())
                : single(choice.draftType(), prompts.get(indexes.getFirst()));
    }

    private static DraftPrompt.Single single(final String type, final TemplatePrompt prompt) {
        return new DraftPrompt.Single(type, prompt.label(), prompt.value(), prompt.welshValue(), prompt.id(),
                prompt.promptRef());
    }

    /** The template indexes of a line's children, in the order the line names them. */
    private static List<Integer> childIndexes(final List<TemplateLine> template, final TemplateLine line) {
        return line.childLineIds().stream().map(child -> IntStream.range(0, template.size())
                        .filter(index -> child.equals(template.get(index).lineId()))
                        .boxed()
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException(
                                "A stored template line links to no line of the template")))
                .toList();
    }

    /** What every copy of one template line shares: its rule type, group and prompts. */
    private record Shape(String ruleType, String group, List<DraftPrompt> prompts) {
    }

    /** A template prompt's prompt choice and its place in the definition. */
    private record Match(int index, ResultDefinition.PromptChoice choice) {
    }

    /** The builder's answer. */
    public sealed interface Outcome permits Built, Undraftable {
    }

    /**
     * The lines, offence by offence, each offence's in template order.
     *
     * @param lines the lines
     */
    public record Built(List<DraftLine> lines) implements Outcome {

        /**
         * Copies the list.
         *
         * @param lines the lines
         */
        public Built {
            lines = List.copyOf(lines);
        }
    }

    /**
     * A template line whose short code has no definition on the date or another definition, a prompt
     * with no prompt choice or of a one-of, or a child whose rule type is missing: the row becomes
     * TECHNICAL_FAILURE (TEMPLATE_LINK) before the save is sent.
     *
     * @param detail the bounded cause, {@code failure=…}
     */
    public record Undraftable(String detail) implements Outcome {
    }
}

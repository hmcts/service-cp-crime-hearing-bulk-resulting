package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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
 * definition), the definition's group and its prompts in the draft's typed form. Each template prompt
 * is matched by {@code promptRef} to its definition prompt's {@code reference}; the parts of a name and
 * address ({@code NAMEADDRESS}, {@code ADDRESS}) are grouped by their reference data key at the first
 * part's place. A definition, a definition prompt or a child's rule type missing on the date makes the
 * template undraftable: nothing is guessed. A link that names no template line is a fault, as for the
 * share. Pure.
 */
public final class DraftBuilder {

    private static final String STANDALONE = "standalone";
    private static final String DEFINITION_MISSING = "failure=definition-missing";
    private static final String PART_TYPE = "TXT";
    private static final Set<String> PART_TYPES = Set.of("NAMEADDRESS", "ADDRESS");

    private DraftBuilder() {
    }

    /**
     * The draft's lines, or why the template cannot be drafted.
     *
     * @param row         the hearing row
     * @param targets     the ids read, in hearing's order
     * @param template    the batch's stored template, in order
     * @param definitions the template's result definitions on the hearing date, by id
     * @param orderedDate the batch's hearing date
     * @return the lines, or the reason
     */
    public static Outcome lines(final HearingRowRef row, final ReadTargets targets, final List<TemplateLine> template,
                                final Map<UUID, ResultDefinition> definitions, final LocalDate orderedDate) {
        final List<List<Integer>> childIndexes = template.stream().map(line -> childIndexes(template, line)).toList();
        // A missing definition is the root cause wherever its line sits, so it is looked for first.
        final Optional<String> failure = template.stream()
                .anyMatch(line -> !definitions.containsKey(line.resultDefinitionId()))
                ? Optional.of(DEFINITION_MISSING)
                : IntStream.range(0, template.size())
                .mapToObj(index -> failure(template, childIndexes, definitions, index))
                .flatMap(Optional::stream)
                .findFirst();
        return failure.<Outcome>map(Undraftable::new).orElseGet(() -> new Built(copies(row, targets, template,
                childIndexes, IntStream.range(0, template.size())
                        .mapToObj(index -> shape(template, childIndexes, definitions, index)).toList(),
                orderedDate)));
    }

    /** Why one template line cannot be drafted, if it cannot; every line's definition is present. */
    private static Optional<String> failure(final List<TemplateLine> template, final List<List<Integer>> childIndexes,
                                            final Map<UUID, ResultDefinition> definitions, final int index) {
        final ResultDefinition definition = definitions.get(template.get(index).resultDefinitionId());
        final String failure;
        if (prompts(template.get(index).prompts(), definition).isEmpty()) {
            failure = "failure=definition-prompt-missing";
        } else if (ruleType(template, childIndexes, definitions, index).isEmpty()) {
            failure = "failure=child-rule-missing";
        } else {
            failure = null;
        }
        return Optional.ofNullable(failure);
    }

    /** What every copy of one template line shares, once the line is known to be draftable. */
    private static Shape shape(final List<TemplateLine> template, final List<List<Integer>> childIndexes,
                               final Map<UUID, ResultDefinition> definitions, final int index) {
        final ResultDefinition definition = definitions.get(template.get(index).resultDefinitionId());
        return new Shape(ruleType(template, childIndexes, definitions, index).orElseThrow(),
                definition.resultDefinitionGroup(), prompts(template.get(index).prompts(), definition).orElseThrow());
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
                                             final Map<UUID, ResultDefinition> definitions, final int index) {
        final Optional<Integer> parent = IntStream.range(0, template.size())
                .filter(candidate -> childIndexes.get(candidate).contains(index)).boxed().findFirst();
        return parent.isEmpty() ? Optional.of(STANDALONE)
                : Optional.ofNullable(definitions.get(template.get(parent.get()).resultDefinitionId()))
                .flatMap(definition -> definition.children().stream()
                        .filter(child -> template.get(index).resultDefinitionId()
                                .equals(child.childResultDefinitionId()))
                        .map(ResultDefinition.Child::ruleType)
                        .filter(rule -> rule != null && !rule.isBlank())
                        .findFirst());
    }

    /**
     * The prompts in template order, a name and address's parts grouped at the first part's place; empty
     * when a prompt has no definition prompt, or a part no reference data key.
     */
    private static Optional<List<DraftPrompt>> prompts(final List<TemplatePrompt> prompts,
                                                       final ResultDefinition definition) {
        final List<Optional<ResultDefinition.Prompt>> matched = prompts.stream()
                .map(prompt -> match(definition, prompt)).toList();
        final boolean unmatched = matched.stream().anyMatch(found -> found.isEmpty()
                || isPart(found.get()) && found.get().referenceDataKey() == null);
        return unmatched ? Optional.empty() : Optional.of(IntStream.range(0, prompts.size()).boxed()
                .collect(Collectors.groupingBy(index -> slot(matched.get(index).orElseThrow(), index),
                        LinkedHashMap::new, Collectors.toList()))
                .values().stream()
                .map(indexes -> toPrompt(prompts, matched, indexes))
                .toList());
    }

    private static Optional<ResultDefinition.Prompt> match(final ResultDefinition definition,
                                                           final TemplatePrompt prompt) {
        return definition.prompts().stream()
                .filter(candidate -> candidate.reference() != null && candidate.reference().equals(prompt.promptRef()))
                .findFirst();
    }

    /** A part's place is its group's; every other prompt has a place of its own. */
    private static String slot(final ResultDefinition.Prompt found, final int index) {
        return isPart(found) ? "group:" + found.referenceDataKey() : "prompt:" + index;
    }

    private static DraftPrompt toPrompt(final List<TemplatePrompt> prompts,
                                        final List<Optional<ResultDefinition.Prompt>> matched,
                                        final List<Integer> indexes) {
        final ResultDefinition.Prompt first = matched.get(indexes.getFirst()).orElseThrow();
        return isPart(first)
                ? new DraftPrompt.Group(first.type(), first.componentLabel(),
                        indexes.stream().map(index -> single(PART_TYPE, prompts.get(index))).toList(), first.id(),
                        first.referenceDataKey())
                : single(first.type(), prompts.get(indexes.getFirst()));
    }

    private static boolean isPart(final ResultDefinition.Prompt prompt) {
        return PART_TYPES.contains(prompt.type());
    }

    private static DraftPrompt.Single single(final String type, final TemplatePrompt prompt) {
        return new DraftPrompt.Single(type, prompt.label(), prompt.value(), prompt.id(), prompt.promptRef());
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
     * A template line whose definition, a prompt whose definition prompt, or a child whose rule type is
     * missing on the date: the row becomes TECHNICAL_FAILURE (TEMPLATE_LINK) before the save is sent.
     *
     * @param detail the bounded cause, {@code failure=…}
     */
    public record Undraftable(String detail) implements Outcome {
    }
}

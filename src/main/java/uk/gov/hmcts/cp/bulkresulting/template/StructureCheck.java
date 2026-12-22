package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.template.NotepadDefinition.ChildDefinition;
import uk.gov.hmcts.cp.bulkresulting.template.NotepadDefinition.RuleType;

/**
 * The {@code STRUCTURE} check (FR-015; plan, template checks), following the hearing user interface's
 * own draft validation. A line's rule type is the {@code ruleType} of its definition among its
 * parent's child result definitions; a line with no parent has none.
 * <ul>
 *   <li>Allowed child: a child line is allowed under its parent only when its definition is among the
 *       parent's child result definitions; no line's definition is excluded from results, whether its
 *       result definition on the date (read 1), its own notepad definition or its parent's entry for it
 *       says so. Read 1's flag is judged for every line with a definition on the date, its notepad
 *       definition its own or not.</li>
 *   <li>Child requirements, against the set of every line's result definition in the template: for
 *       {@code oneOf} and {@code atleastOneOf} at least one listed child's own {@code code} is in the set
 *       (reference data's {@code childResultCodes} is not read and does not meet the rule, as in the
 *       hearing user interface's draft validation); for {@code mandatory} every listed child is, unless the line's
 *       definition is conditionally mandatory; {@code optional} children are never required.</li>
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

    private static final String CHILD_LINE_IDS = "childLineIds";
    private static final Set<RuleType> NOT_PRISTINE = Set.of(RuleType.ONE_OF, RuleType.ATLEAST_ONE_OF);

    private StructureCheck() {
    }

    /**
     * The template's structure problems.
     *
     * @param lines       the template's lines, in order
     * @param notepads    each line's notepad definition, in line order; null for a line not judged
     * @param definitions each line's result definition on the hearing date (read 1), in line order; null
     *                    for a line with none
     * @param hearingDate the hearing date
     * @return the problems, in line order; empty when the structure holds
     */
    public static List<TemplateProblem> problems(final List<TemplateLine> lines, final List<NotepadDefinition> notepads,
                                                 final List<ResultDefinitionFacts> definitions,
                                                 final LocalDate hearingDate) {
        final Tree tree = Tree.build(lines, notepads);
        final Set<String> present = lines.stream().map(line -> key(line.resultDefinitionId()))
                .collect(Collectors.toSet());
        final List<TemplateProblem> problems = new ArrayList<>();
        for (int index = 0; index < lines.size(); index++) {
            final int lineIndex = index;
            if (tree.excluded(index) || excludedByDefinition(definitions, index)) {
                problems.add(new TemplateProblem(index, TemplateCheck.STRUCTURE, "resultDefinitionId", null,
                        text(lines.get(index).resultDefinitionId()), hearingDate));
            }
            tree.judged(index).ifPresent(notepad -> {
                problems.addAll(notAllowed(tree, lineIndex, notepad, hearingDate));
                if (!tree.inOptionalBranch(lineIndex)) {
                    unmet(notepad, present).forEach(expected -> problems.add(new TemplateProblem(lineIndex,
                            TemplateCheck.STRUCTURE, CHILD_LINE_IDS, expected, null, hearingDate)));
                }
            });
        }
        return List.copyOf(problems);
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
        final Tree tree = Tree.build(lines, notepads);
        return IntStream.range(0, lines.size()).filter(tree::inOptionalBranch).boxed()
                .collect(Collectors.toUnmodifiableSet());
    }

    /** Whether the line's result definition on the date (read 1) is excluded from results. */
    private static boolean excludedByDefinition(final List<ResultDefinitionFacts> definitions, final int index) {
        final ResultDefinitionFacts definition = definitions.get(index);
        return definition != null && definition.excludedFromResults();
    }

    /** The line's child links whose definition its own definition does not allow. */
    private static List<TemplateProblem> notAllowed(final Tree tree, final int index, final NotepadDefinition notepad,
                                                    final LocalDate hearingDate) {
        final List<TemplateProblem> problems = new ArrayList<>();
        final List<Integer> children = tree.childLinks(index);
        for (int position = 0; position < children.size(); position++) {
            final Integer child = children.get(position);
            final UUID definition = child == null ? null : tree.lines().get(child).resultDefinitionId();
            if (child != null && entry(notepad, definition).isEmpty()) {
                problems.add(new TemplateProblem(index, TemplateCheck.STRUCTURE, CHILD_LINE_IDS + "[" + position + "]",
                        null, text(definition), hearingDate));
            }
        }
        return problems;
    }

    /**
     * What the line's definition requires and the template lacks: each mandatory child's short code
     * (its code when it has none), unless the definition is conditionally mandatory; then the rule
     * type of a one-of or at-least-one rule none of whose children is present.
     */
    private static List<String> unmet(final NotepadDefinition notepad, final Set<String> present) {
        final List<String> unmet = new ArrayList<>();
        if (!notepad.conditionalMandatory()) {
            notepad.childResultDefinitions().stream()
                    .filter(child -> child.ruleType() == RuleType.MANDATORY && !present.contains(key(child.code())))
                    .forEach(child -> unmet.add(child.shortCode() == null ? child.code() : child.shortCode()));
        }
        for (final RuleType rule : List.of(RuleType.ONE_OF, RuleType.ATLEAST_ONE_OF)) {
            final List<ChildDefinition> listed = notepad.childResultDefinitions().stream()
                    .filter(child -> child.ruleType() == rule).toList();
            final boolean met = listed.stream().anyMatch(child -> present.contains(key(child.code())));
            if (!listed.isEmpty() && !met) {
                unmet.add(rule.value());
            }
        }
        return unmet;
    }

    /** The parent's child result definition for a definition, matched by code, case ignored. */
    private static Optional<ChildDefinition> entry(final NotepadDefinition parent, final UUID definition) {
        final String key = key(definition);
        return parent.childResultDefinitions().stream().filter(child -> key(child.code()).equals(key)).findFirst();
    }

    private static String key(final Object value) {
        return PromptIndex.key(text(value));
    }

    private static String text(final Object value) {
        return value == null ? null : value.toString();
    }

    /**
     * The template's lines as a tree: each line's resolved child links, its first parent and its notepad
     * definition when it is the line's own.
     */
    private record Tree(List<TemplateLine> lines, List<NotepadDefinition> notepads, List<List<Integer>> children,
                        Map<Integer, Integer> parents) {

        /* default */ static Tree build(final List<TemplateLine> lines, final List<NotepadDefinition> notepads) {
            final Map<UUID, Integer> firstIndex = new HashMap<>();
            for (int index = lines.size() - 1; index >= 0; index--) {
                if (lines.get(index).lineId() != null) {
                    firstIndex.put(lines.get(index).lineId(), index);
                }
            }
            final List<List<Integer>> children = new ArrayList<>();
            final Map<Integer, Integer> parents = new HashMap<>();
            for (int index = 0; index < lines.size(); index++) {
                final List<Integer> links = resolve(lines.get(index).childLineIds(), firstIndex);
                for (final Integer child : links) {
                    if (child != null) {
                        parents.putIfAbsent(child, index);
                    }
                }
                children.add(links);
            }
            return new Tree(lines, notepads, children, parents);
        }

        private static List<Integer> resolve(final List<UUID> childLineIds, final Map<UUID, Integer> firstIndex) {
            final List<Integer> links = new ArrayList<>();
            childLineIds.forEach(child -> links.add(firstIndex.get(child)));
            return links;
        }

        /* default */ List<Integer> childLinks(final int index) {
            return children.get(index);
        }

        /** The line's notepad definition when it is the line's own. */
        /* default */ Optional<NotepadDefinition> judged(final int index) {
            final NotepadDefinition notepad = notepads.get(index);
            return notepad != null && LineFieldCheck.comparable(lines.get(index), notepad)
                    ? Optional.of(notepad) : Optional.empty();
        }

        /** Whether the line's own definition, or its parent's entry for it, is excluded from results. */
        /* default */ boolean excluded(final int index) {
            return judged(index).map(NotepadDefinition::excludedFromResults).orElse(false)
                    || parentEntry(index).map(ChildDefinition::excludedFromResults).orElse(false);
        }

        private Optional<ChildDefinition> parentEntry(final int index) {
            final Integer parent = parents.get(index);
            return parent == null ? Optional.empty() : entryUnder(parent, index);
        }

        private Optional<ChildDefinition> entryUnder(final int parent, final int child) {
            return judged(parent).flatMap(notepad -> entry(notepad, lines.get(child).resultDefinitionId()));
        }

        private RuleType ruleType(final int index) {
            return parentEntry(index).map(ChildDefinition::ruleType).orElse(null);
        }

        /* default */ boolean inOptionalBranch(final int index) {
            final boolean own = ruleType(index) == RuleType.OPTIONAL && optionalRoot(index, false);
            final Set<Integer> seen = new HashSet<>();
            Integer ancestor = parents.get(index);
            while (ancestor != null && seen.add(ancestor) && ruleType(ancestor) != RuleType.OPTIONAL) {
                ancestor = parents.get(ancestor);
            }
            return own || ancestor != null && ruleType(ancestor) == RuleType.OPTIONAL
                    && optionalRoot(ancestor, true);
        }

        /** An optional line that roots a branch: no prompts, a pristine subtree and, as an ancestor, not
         * conditionally mandatory. */
        private boolean optionalRoot(final int index, final boolean asAncestor) {
            final boolean conditional = asAncestor
                    && judged(index).map(NotepadDefinition::conditionalMandatory).orElse(false);
            return !conditional && lines.get(index).prompts().isEmpty() && pristine(index, new HashSet<>());
        }

        /** Every child has no prompts, a rule type other than one-of or at-least-one, and is pristine. */
        private boolean pristine(final int index, final Set<Integer> visiting) {
            return !visiting.add(index) || children.get(index).stream()
                    .filter(Objects::nonNull)
                    .allMatch(child -> entryUnder(index, child).map(ChildDefinition::ruleType)
                            .filter(NOT_PRISTINE::contains).isEmpty()
                            && lines.get(child).prompts().isEmpty() && pristine(child, visiting));
        }
    }
}

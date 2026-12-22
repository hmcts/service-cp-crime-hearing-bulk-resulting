package uk.gov.hmcts.cp.bulkresulting.template;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.HEARING_DATE;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.id;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;
import uk.gov.hmcts.cp.bulkresulting.template.NotepadDefinition.ChildDefinition;
import uk.gov.hmcts.cp.bulkresulting.template.NotepadDefinition.RuleType;

class StructureCheckTest {

    /** Result definitions. */
    private static final UUID ROOT = id(1);
    private static final UUID OPT = id(2);
    private static final UUID INNER = id(3);
    private static final UUID ABSENT = id(4);
    private static final UUID MAND = id(5);
    private static final UUID CHOICE_A = id(6);
    private static final UUID CHOICE_B = id(7);
    private static final UUID OTHER = id(8);

    private static final TemplatePrompt A_PROMPT = new TemplatePrompt(id(50), "ref", "Label", "value", null);

    /** One template line under construction, with its notepad definition. */
    private static final class LineSpec {
        private final UUID lineId;
        private final UUID definition;
        private final List<UUID> children = new ArrayList<>();
        private final List<ChildDefinition> allowed = new ArrayList<>();
        private List<TemplatePrompt> prompts = List.of();
        private boolean conditionalMandatory;
        private boolean excludedFromResults;
        private boolean excludedByDefinition;
        private boolean judged = true;

        LineSpec(final int number, final UUID definition) {
            this.lineId = id(100 + number);
            this.definition = definition;
        }

        LineSpec child(final LineSpec line) {
            children.add(line.lineId);
            return this;
        }

        LineSpec linksTo(final UUID lineIdOfNoLine) {
            children.add(lineIdOfNoLine);
            return this;
        }

        LineSpec allows(final UUID child, final RuleType ruleType, final UUID... listed) {
            allowed.add(new ChildDefinition(child.toString(), "SC" + child.toString().substring(34), ruleType,
                    Arrays.stream(listed).map(UUID::toString).toList(), false));
            return this;
        }

        LineSpec allowsExcluded(final UUID child) {
            allowed.add(new ChildDefinition(child.toString(), null, RuleType.OPTIONAL, List.of(), true));
            return this;
        }

        LineSpec prompted() {
            prompts = List.of(A_PROMPT);
            return this;
        }

        LineSpec conditionallyMandatory() {
            conditionalMandatory = true;
            return this;
        }

        LineSpec excluded() {
            excludedFromResults = true;
            return this;
        }

        LineSpec excludedInResultDefinitions() {
            excludedByDefinition = true;
            return this;
        }

        LineSpec notJudged() {
            judged = false;
            return this;
        }

        TemplateLine line() {
            return new TemplateLine(lineId, children, definition, "SC", "Label", ResultLevel.OFFENCE, "F", null, null,
                    prompts);
        }

        ResultDefinitionFacts facts() {
            return new ResultDefinitionFacts(definition, "SC", "Label", ResultLevel.OFFENCE, "F", "N",
                    List.of("BulkResulting"), excludedByDefinition);
        }

        NotepadDefinition notepad() {
            return judged ? new NotepadDefinition(definition, false, null, conditionalMandatory, excludedFromResults, List.of(),
                    allowed) : null;
        }
    }

    private static List<TemplateProblem> problems(final LineSpec... lines) {
        return StructureCheck.problems(Arrays.stream(lines).map(LineSpec::line).toList(),
                Arrays.stream(lines).map(LineSpec::notepad).toList(), Arrays.stream(lines).map(LineSpec::facts).toList(),
                HEARING_DATE);
    }

    private static List<Integer> branch(final LineSpec... lines) {
        return StructureCheck.inOptionalBranch(Arrays.stream(lines).map(LineSpec::line).toList(),
                Arrays.stream(lines).map(LineSpec::notepad).toList()).stream().sorted().toList();
    }

    private static TemplateProblem structure(final int lineIndex, final String field, final String expected,
                                             final String sent) {
        return new TemplateProblem(lineIndex, TemplateCheck.STRUCTURE, field, expected, sent, HEARING_DATE);
    }

    private static String shortCode(final UUID definition) {
        return "SC" + definition.toString().substring(34);
    }

    @Nested
    @DisplayName("Allowed children and excluded results")
    class Allowed {

        @Test
        void problems_with_an_allowed_child_should_be_empty() {
            final LineSpec child = new LineSpec(2, OPT);

            assertThat(problems(new LineSpec(1, ROOT).allows(OPT, RuleType.OPTIONAL).child(child), child)).isEmpty();
        }

        @Test
        void problems_with_a_child_not_allowed_should_name_its_link() {
            final LineSpec allowed = new LineSpec(2, OPT);
            final LineSpec other = new LineSpec(3, OTHER);

            assertThat(problems(new LineSpec(1, ROOT).allows(OPT, RuleType.OPTIONAL).child(allowed).child(other),
                    allowed, other)).containsExactly(structure(0, "childLineIds[1]", null, OTHER.toString()));
        }

        @Test
        void problems_with_a_definition_excluded_from_results_should_name_the_line() {
            assertThat(problems(new LineSpec(1, ROOT), new LineSpec(2, OTHER).excluded()))
                    .containsExactly(structure(1, "resultDefinitionId", null, OTHER.toString()));
        }

        @Test
        void problems_with_a_child_its_parent_lists_as_excluded_should_name_the_child() {
            final LineSpec child = new LineSpec(2, OPT);

            assertThat(problems(new LineSpec(1, ROOT).allowsExcluded(OPT).child(child), child))
                    .containsExactly(structure(1, "resultDefinitionId", null, OPT.toString()));
        }

        @Test
        void problems_with_a_top_level_line_its_result_definition_excludes_from_results_should_name_the_line() {
            assertThat(problems(new LineSpec(1, ROOT).excludedInResultDefinitions(), new LineSpec(2, OTHER)))
                    .containsExactly(structure(0, "resultDefinitionId", null, ROOT.toString()));
        }

        @Test
        void problems_with_a_child_its_result_definition_excludes_from_results_should_name_the_child() {
            final LineSpec child = new LineSpec(2, OPT).excludedInResultDefinitions();

            assertThat(problems(new LineSpec(1, ROOT).allows(OPT, RuleType.OPTIONAL).child(child), child))
                    .containsExactly(structure(1, "resultDefinitionId", null, OPT.toString()));
        }

        @Test
        void problems_with_a_line_its_result_definition_excludes_should_name_it_even_when_its_notepad_is_not_its_own() {
            assertThat(problems(new LineSpec(1, ROOT).excludedInResultDefinitions().notJudged()))
                    .containsExactly(structure(0, "resultDefinitionId", null, ROOT.toString()));
        }

        @Test
        void problems_with_a_line_not_judged_should_not_judge_its_children_or_itself() {
            final LineSpec other = new LineSpec(2, OTHER).excluded().notJudged();

            assertThat(problems(new LineSpec(1, ROOT).notJudged().allows(MAND, RuleType.MANDATORY).child(other), other))
                    .isEmpty();
        }
    }

    @Nested
    @DisplayName("Child requirements, against every line of the template")
    class Requirements {

        @Test
        void problems_with_a_mandatory_child_present_should_be_empty() {
            final LineSpec mandatory = new LineSpec(2, MAND);

            assertThat(problems(new LineSpec(1, ROOT).allows(MAND, RuleType.MANDATORY).child(mandatory), mandatory))
                    .isEmpty();
        }

        @Test
        void problems_with_a_mandatory_child_absent_should_name_it() {
            assertThat(problems(new LineSpec(1, ROOT).allows(MAND, RuleType.MANDATORY).allows(OPT, RuleType.OPTIONAL)))
                    .containsExactly(structure(0, "childLineIds", shortCode(MAND), null));
        }

        @Test
        void problems_with_a_mandatory_child_absent_under_a_conditionally_mandatory_line_should_be_empty() {
            assertThat(problems(new LineSpec(1, ROOT).allows(MAND, RuleType.MANDATORY).conditionallyMandatory()))
                    .isEmpty();
        }

        @Test
        void problems_with_a_mandatory_child_met_by_a_line_that_is_not_a_child_should_be_empty() {
            assertThat(problems(new LineSpec(1, ROOT).allows(MAND, RuleType.MANDATORY), new LineSpec(2, MAND))).isEmpty();
        }

        @Test
        void problems_with_one_of_its_one_of_children_present_should_be_empty() {
            final LineSpec chosen = new LineSpec(2, CHOICE_B);

            assertThat(problems(new LineSpec(1, ROOT).allows(CHOICE_A, RuleType.ONE_OF).allows(CHOICE_B, RuleType.ONE_OF)
                    .child(chosen), chosen)).isEmpty();
        }

        @Test
        void problems_with_none_of_its_one_of_children_present_should_name_the_rule() {
            assertThat(problems(new LineSpec(1, ROOT).allows(CHOICE_A, RuleType.ONE_OF)
                    .allows(CHOICE_B, RuleType.ONE_OF)))
                    .containsExactly(structure(0, "childLineIds", "oneOf", null));
        }

        @Test
        void problems_with_only_a_code_a_one_of_child_lists_present_should_name_the_rule() {
            assertThat(problems(new LineSpec(1, ROOT).allows(CHOICE_A, RuleType.ONE_OF, CHOICE_B),
                    new LineSpec(2, CHOICE_B))).containsExactly(structure(0, "childLineIds", "oneOf", null));
        }

        @Test
        void problems_with_only_a_code_an_at_least_one_child_lists_present_should_name_the_rule() {
            assertThat(problems(new LineSpec(1, ROOT).allows(CHOICE_A, RuleType.ATLEAST_ONE_OF, CHOICE_B),
                    new LineSpec(2, CHOICE_B))).containsExactly(structure(0, "childLineIds", "atleastOneOf", null));
        }

        @Test
        void problems_with_at_least_one_child_present_should_be_empty() {
            final LineSpec first = new LineSpec(2, CHOICE_A);
            final LineSpec second = new LineSpec(3, CHOICE_B);

            assertThat(problems(new LineSpec(1, ROOT).allows(CHOICE_A, RuleType.ATLEAST_ONE_OF)
                    .allows(CHOICE_B, RuleType.ATLEAST_ONE_OF).child(first).child(second), first, second)).isEmpty();
        }

        @Test
        void problems_with_none_of_its_at_least_one_children_present_should_name_the_rule() {
            assertThat(problems(new LineSpec(1, ROOT).allows(CHOICE_A, RuleType.ATLEAST_ONE_OF)))
                    .containsExactly(structure(0, "childLineIds", "atleastOneOf", null));
        }

        @Test
        void problems_with_optional_children_absent_should_be_empty() {
            assertThat(problems(new LineSpec(1, ROOT).allows(OPT, RuleType.OPTIONAL))).isEmpty();
        }

        @Test
        void problems_with_several_requirements_unmet_should_name_each_in_line_order() {
            assertThat(problems(new LineSpec(1, ROOT).allows(CHOICE_A, RuleType.ONE_OF),
                    new LineSpec(2, OTHER).allows(MAND, RuleType.MANDATORY).allows(ABSENT, RuleType.MANDATORY)))
                    .containsExactly(structure(0, "childLineIds", "oneOf", null),
                            structure(1, "childLineIds", shortCode(MAND), null),
                            structure(1, "childLineIds", shortCode(ABSENT), null));
        }
    }

    @Nested
    @DisplayName("Optional branches")
    class OptionalBranches {

        @Test
        void problems_with_an_optional_line_with_no_prompts_should_not_check_its_requirements() {
            final LineSpec optional = new LineSpec(2, OPT).allows(ABSENT, RuleType.MANDATORY);
            final LineSpec[] lines = {new LineSpec(1, ROOT).allows(OPT, RuleType.OPTIONAL).child(optional), optional};

            assertThat(problems(lines)).isEmpty();
            assertThat(branch(lines)).containsExactly(1);
        }

        @Test
        void problems_with_an_optional_line_carrying_a_prompt_should_check_its_requirements() {
            final LineSpec optional = new LineSpec(2, OPT).allows(ABSENT, RuleType.MANDATORY).prompted();
            final LineSpec[] lines = {new LineSpec(1, ROOT).allows(OPT, RuleType.OPTIONAL).child(optional), optional};

            assertThat(problems(lines)).containsExactly(structure(1, "childLineIds", shortCode(ABSENT), null));
            assertThat(branch(lines)).isEmpty();
        }

        @Test
        void problems_with_a_nested_optional_branch_should_be_empty() {
            final LineSpec inner = new LineSpec(3, INNER).allows(ABSENT, RuleType.MANDATORY);
            final LineSpec optional = new LineSpec(2, OPT).allows(INNER, RuleType.OPTIONAL).child(inner);
            final LineSpec[] lines = {new LineSpec(1, ROOT).allows(OPT, RuleType.OPTIONAL).child(optional), optional, inner};

            assertThat(problems(lines)).isEmpty();
            assertThat(branch(lines)).containsExactly(1, 2);
        }

        @Test
        void problems_with_the_nested_branch_and_a_mandatory_inner_line_should_be_empty() {
            final LineSpec inner = new LineSpec(3, INNER).allows(ABSENT, RuleType.MANDATORY);
            final LineSpec optional = new LineSpec(2, OPT).allows(INNER, RuleType.MANDATORY).child(inner);
            final LineSpec[] lines = {new LineSpec(1, ROOT).allows(OPT, RuleType.OPTIONAL).child(optional), optional, inner};

            assertThat(problems(lines)).isEmpty();
            assertThat(branch(lines)).containsExactly(1, 2);
        }

        @Test
        void problems_with_the_nested_branch_once_the_inner_line_carries_a_prompt_should_name_its_requirement() {
            final LineSpec inner = new LineSpec(3, INNER).allows(ABSENT, RuleType.MANDATORY).prompted();
            final LineSpec optional = new LineSpec(2, OPT).allows(INNER, RuleType.MANDATORY).child(inner);
            final LineSpec[] lines = {new LineSpec(1, ROOT).allows(OPT, RuleType.OPTIONAL).child(optional), optional, inner};

            assertThat(problems(lines)).containsExactly(structure(2, "childLineIds", shortCode(ABSENT), null));
            assertThat(branch(lines)).isEmpty();
        }

        @Test
        void problems_with_a_conditionally_mandatory_optional_ancestor_should_check_the_inner_line() {
            final LineSpec inner = new LineSpec(3, INNER).allows(ABSENT, RuleType.MANDATORY);
            final LineSpec optional = new LineSpec(2, OPT).allows(INNER, RuleType.MANDATORY).child(inner)
                    .conditionallyMandatory();
            final LineSpec[] lines = {new LineSpec(1, ROOT).allows(OPT, RuleType.OPTIONAL).child(optional), optional, inner};

            assertThat(problems(lines)).containsExactly(structure(2, "childLineIds", shortCode(ABSENT), null));
            assertThat(branch(lines)).containsExactly(1);
        }

        @Test
        void problems_with_a_one_of_child_under_an_optional_line_should_check_its_requirements() {
            final LineSpec choice = new LineSpec(3, CHOICE_A);
            final LineSpec optional = new LineSpec(2, OPT).allows(CHOICE_A, RuleType.ONE_OF)
                    .allows(ABSENT, RuleType.MANDATORY).child(choice);
            final LineSpec[] lines = {new LineSpec(1, ROOT).allows(OPT, RuleType.OPTIONAL).child(optional), optional, choice};

            assertThat(problems(lines)).containsExactly(structure(1, "childLineIds", shortCode(ABSENT), null));
            assertThat(branch(lines)).isEmpty();
        }

        @Test
        void problems_with_an_optional_child_under_an_optional_line_should_keep_the_branch() {
            final LineSpec choice = new LineSpec(3, CHOICE_A);
            final LineSpec optional = new LineSpec(2, OPT).allows(CHOICE_A, RuleType.OPTIONAL)
                    .allows(ABSENT, RuleType.MANDATORY).child(choice);
            final LineSpec[] lines = {new LineSpec(1, ROOT).allows(OPT, RuleType.OPTIONAL).child(optional), optional, choice};

            assertThat(problems(lines)).isEmpty();
            assertThat(branch(lines)).containsExactly(1, 2);
        }

        @Test
        void problems_with_a_line_with_no_parent_should_check_its_requirements() {
            final LineSpec[] lines = {new LineSpec(1, OPT).allows(ABSENT, RuleType.MANDATORY)};

            assertThat(problems(lines)).containsExactly(structure(0, "childLineIds", shortCode(ABSENT), null));
            assertThat(branch(lines)).isEmpty();
        }

        @Test
        void problems_with_an_optional_branch_should_still_check_allowed_children_and_exclusion() {
            final LineSpec other = new LineSpec(3, OTHER).excluded();
            final LineSpec optional = new LineSpec(2, OPT).child(other);
            final LineSpec[] lines = {new LineSpec(1, ROOT).allows(OPT, RuleType.OPTIONAL).child(optional), optional, other};

            assertThat(problems(lines)).containsExactly(structure(1, "childLineIds[0]", null, OTHER.toString()),
                    structure(2, "resultDefinitionId", null, OTHER.toString()));
            assertThat(branch(lines)).containsExactly(1, 2);
        }
    }

    @Nested
    @DisplayName("Broken links, left to TEMPLATE_LINK, still terminate")
    class BrokenLinks {

        @Test
        void problems_with_a_link_to_no_line_should_name_no_problem_for_it_and_still_judge_requirements() {
            final LineSpec[] lines = {new LineSpec(1, ROOT).allows(MAND, RuleType.MANDATORY).linksTo(id(199))};

            assertThat(problems(lines)).containsExactly(structure(0, "childLineIds", shortCode(MAND), null));
            assertThat(branch(lines)).isEmpty();
        }

        @Test
        void problems_with_a_cycle_of_optional_lines_should_terminate_and_keep_the_branch() {
            final LineSpec first = new LineSpec(1, OPT).allows(INNER, RuleType.OPTIONAL)
                    .allows(ABSENT, RuleType.MANDATORY);
            final LineSpec second = new LineSpec(2, INNER).allows(OPT, RuleType.OPTIONAL);
            first.child(second);
            second.child(first);

            assertThat(problems(first, second)).isEmpty();
            assertThat(branch(first, second)).containsExactly(0, 1);
        }

        @Test
        void problems_with_a_cycle_of_mandatory_lines_should_terminate_and_judge_requirements() {
            final LineSpec first = new LineSpec(1, OPT).allows(INNER, RuleType.MANDATORY)
                    .allows(ABSENT, RuleType.MANDATORY);
            final LineSpec second = new LineSpec(2, INNER).allows(OPT, RuleType.MANDATORY);
            first.child(second);
            second.child(first);

            assertThat(problems(first, second)).containsExactly(structure(0, "childLineIds", shortCode(ABSENT), null));
            assertThat(branch(first, second)).isEmpty();
        }

        @Test
        void problems_with_a_self_linked_line_should_terminate_and_judge_requirements() {
            final LineSpec self = new LineSpec(1, OPT).allows(OPT, RuleType.MANDATORY).allows(ABSENT, RuleType.MANDATORY);
            self.child(self);

            assertThat(problems(self)).containsExactly(structure(0, "childLineIds", shortCode(ABSENT), null));
            assertThat(branch(self)).isEmpty();
        }
    }
}

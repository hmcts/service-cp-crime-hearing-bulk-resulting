package uk.gov.hmcts.cp.bulkresulting.template;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.HEARING_DATE;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.choice;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.id;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.part;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.prompt;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;

class PromptCheckTest {

    private static final UUID DEFINITION = id(1);

    private static final NotepadDefinition.PromptChoice TEXT = choice(id(11), "TXT", true, false, List.of(),
            List.of());
    private static final NotepadDefinition.PromptChoice NOTE = choice(id(12), "TXT", false, true, List.of(),
            List.of());
    private static final NotepadDefinition.PromptChoice DATE = choice(id(13), "DATE");
    private static final NotepadDefinition.PromptPart NAME = part(id(21), true);
    private static final NotepadDefinition.PromptPart POSTCODE = part(id(22), false);
    private static final NotepadDefinition.PromptChoice ADDRESS = choice(id(14), "NAMEADDRESS", true, false,
            List.of(), List.of(NAME, POSTCODE));
    private static final NotepadDefinition.PromptPart FIRST = part(id(31), false);
    private static final NotepadDefinition.PromptPart SECOND = part(id(32), false);
    private static final NotepadDefinition.PromptChoice ONE_OF = choice(id(15), "ONEOF", true, false, List.of(),
            List.of(FIRST, SECOND));
    private static final NotepadDefinition.PromptChoice HIDDEN = new NotepadDefinition.PromptChoice(
            id(16).toString(), "refHidden", "Hidden", "TXT", true, true, false, List.of(), null, null, null, null,
            false, null, List.of());

    private static final NotepadDefinition NOTEPAD = new NotepadDefinition(DEFINITION, false, null, false, false,
            List.of(TEXT, NOTE, DATE, ADDRESS, ONE_OF, HIDDEN), List.of());

    /** Every required prompt, as the hearing user interface sends it. */
    private static List<TemplatePrompt> complete() {
        return List.of(prompt(TEXT, "text"), prompt(NAME, "A Name"), prompt(FIRST, "first"));
    }

    private static List<TemplateProblem> problems(final List<TemplatePrompt> prompts) {
        return PromptCheck.problems(2, line(prompts), NOTEPAD, false, HEARING_DATE);
    }

    private static TemplateLine line(final List<TemplatePrompt> prompts) {
        return new TemplateLine(id(100), List.of(), DEFINITION, "SC", "Label", null, "F", null, null, prompts);
    }

    private static TemplateProblem problem(final String field, final String expected, final String sent) {
        return new TemplateProblem(2, TemplateCheck.PROMPT, field, expected, sent, HEARING_DATE);
    }

    private static List<TemplatePrompt> with(final List<TemplatePrompt> prompts, final TemplatePrompt... more) {
        final List<TemplatePrompt> all = new ArrayList<>(prompts);
        all.addAll(List.of(more));
        return all;
    }

    @Nested
    @DisplayName("Prompts belong to the definition")
    class Belong {

        @Test
        void problems_with_every_required_prompt_as_sent_should_be_empty() {
            assertThat(problems(complete())).isEmpty();
        }

        @Test
        void problems_with_a_prompt_of_no_choice_should_name_its_id() {
            final UUID unknown = id(99);

            assertThat(problems(with(complete(), new TemplatePrompt(unknown, "refX", "X", "v", null))))
                    .containsExactly(problem("prompts[3].id", null, unknown.toString()));
        }

        @Test
        void problems_with_a_choice_code_in_upper_case_should_be_empty() {
            final NotepadDefinition.PromptChoice upper = new NotepadDefinition.PromptChoice(
                    "D0000000-0000-4000-8000-0000000000AA", "refUpper", "Upper", "TXT", false, false, false,
                    List.of(), null, null, null, null, false, null, List.of());
            final NotepadDefinition notepad = new NotepadDefinition(DEFINITION, false, null, false, false,
                    List.of(upper), List.of());

            assertThat(PromptCheck.problems(2, line(List.of(new TemplatePrompt(
                    UUID.fromString("d0000000-0000-4000-8000-0000000000aa"), "refUpper", "Upper", "v", null))),
                    notepad, false, HEARING_DATE)).isEmpty();
        }

        @Test
        void problems_with_another_prompt_ref_should_name_it() {
            assertThat(problems(List.of(new TemplatePrompt(id(11), "refOther", TEXT.label(), "text", null),
                    prompt(NAME, "A Name"), prompt(FIRST, "first"))))
                    .containsExactly(problem("prompts[0].promptRef", TEXT.promptRef(), "refOther"));
        }

        @Test
        void problems_with_another_label_should_name_it() {
            assertThat(problems(List.of(new TemplatePrompt(id(11), TEXT.promptRef(), "Other label", "text", null),
                    prompt(NAME, "A Name"), prompt(FIRST, "first"))))
                    .containsExactly(problem("prompts[0].label", TEXT.label(), "Other label"));
        }

        @Test
        void problems_with_a_part_of_another_reference_should_name_it() {
            assertThat(problems(List.of(prompt(TEXT, "text"),
                    new TemplatePrompt(id(21), "refOther", NAME.label(), "A Name", null), prompt(FIRST, "first"))))
                    .containsExactly(problem("prompts[1].promptRef", NAME.promptRef(), "refOther"));
        }
    }

    @Nested
    @DisplayName("Name and address: flattened into its parts")
    class Address {

        @Test
        void problems_with_every_part_sent_should_be_empty() {
            assertThat(problems(with(complete(), prompt(POSTCODE, "AB1 2CD")))).isEmpty();
        }

        @Test
        void problems_with_the_address_sent_whole_should_name_it() {
            assertThat(problems(with(complete(), prompt(ADDRESS, "whole"))))
                    .containsExactly(problem("prompts[3].id", null, id(14).toString()));
        }

        @Test
        void problems_with_a_required_part_missing_should_name_it() {
            assertThat(problems(List.of(prompt(TEXT, "text"), prompt(POSTCODE, "AB1 2CD"), prompt(FIRST, "first"))))
                    .containsExactly(problem("prompts", NAME.promptRef(), null));
        }

        @Test
        void problems_with_an_optional_address_and_its_required_part_missing_should_be_empty() {
            final NotepadDefinition.PromptChoice optional = choice(id(14), "ADDRESS", false, false, List.of(),
                    List.of(NAME, POSTCODE));
            final NotepadDefinition notepad = new NotepadDefinition(DEFINITION, false, null, false, false,
                    List.of(optional), List.of());

            assertThat(PromptCheck.problems(2, line(List.of()), notepad, false, HEARING_DATE)).isEmpty();
        }

        @Test
        void problems_with_a_part_repeated_should_name_the_repeat() {
            assertThat(problems(with(complete(), prompt(NAME, "Another Name"))))
                    .containsExactly(problem("prompts[3].id", null, id(21).toString()));
        }
    }

    /**
     * Reference data gives every part of a name and address the address's own code, and the hearing user
     * interface sends each part under that code with the part's own reference and label (the STE-42
     * captures under {@code parity/}): a part is the one of that code with the reference sent.
     */
    @Nested
    @DisplayName("Name and address: parts sharing the address's code")
    class SharedCode {

        private static final UUID SHARED = id(41);
        private static final NotepadDefinition.PromptPart ORGANISATION = sharing("refOrg", "Organisation name", true);
        private static final NotepadDefinition.PromptPart LINE_1 = sharing("refLine1", "Address line 1", true);
        private static final NotepadDefinition.PromptPart LINE_2 = sharing("refLine2", "Address line 2", false);
        private static final NotepadDefinition.PromptChoice HOUSE = choice(SHARED, "NAMEADDRESS", true, false,
                List.of(), List.of(ORGANISATION, LINE_1, LINE_2));
        private static final NotepadDefinition SHARED_NOTEPAD = new NotepadDefinition(DEFINITION, false, null,
                false, false, List.of(HOUSE), List.of());

        private static NotepadDefinition.PromptPart sharing(final String promptRef, final String label,
                                                           final boolean required) {
            return new NotepadDefinition.PromptPart(SHARED.toString(), promptRef, label, "TXT", "part", required,
                    null, null, null, null);
        }

        private static List<TemplateProblem> sharedProblems(final TemplatePrompt... prompts) {
            return PromptCheck.problems(2, line(List.of(prompts)), SHARED_NOTEPAD, false, HEARING_DATE);
        }

        @Test
        void problems_with_each_part_sent_under_the_shared_code_should_be_empty() {
            assertThat(sharedProblems(prompt(ORGANISATION, "Synthetic Court"), prompt(LINE_1, "1 Synthetic Street"),
                    prompt(LINE_2, "Synthetic Town"))).isEmpty();
        }

        @Test
        void problems_with_an_optional_part_left_out_should_be_empty() {
            assertThat(sharedProblems(prompt(ORGANISATION, "Synthetic Court"), prompt(LINE_1, "1 Synthetic Street")))
                    .isEmpty();
        }

        @Test
        void problems_with_a_required_part_left_out_should_name_it() {
            assertThat(sharedProblems(prompt(ORGANISATION, "Synthetic Court"), prompt(LINE_2, "Synthetic Town")))
                    .containsExactly(problem("prompts", "refLine1", null));
        }

        @Test
        void problems_with_a_part_sent_twice_should_name_the_repeat() {
            assertThat(sharedProblems(prompt(ORGANISATION, "Synthetic Court"), prompt(LINE_1, "1 Synthetic Street"),
                    prompt(LINE_1, "2 Synthetic Street")))
                    .containsExactly(problem("prompts[2].id", null, SHARED.toString()));
        }

        @Test
        void problems_with_a_reference_no_part_of_the_code_has_should_name_it_and_the_part_it_repeats() {
            assertThat(sharedProblems(prompt(ORGANISATION, "Synthetic Court"), prompt(LINE_1, "1 Synthetic Street"),
                    new TemplatePrompt(SHARED, "refOther", "Organisation name", "x", null)))
                    .containsExactly(problem("prompts[2].promptRef", "refOrg", "refOther"),
                            problem("prompts[2].id", null, SHARED.toString()));
        }

        @Test
        void problems_with_two_unknown_references_resolving_to_one_part_should_name_the_repeat_too() {
            assertThat(sharedProblems(new TemplatePrompt(SHARED, "refOther1", "Organisation name", "x", null),
                    new TemplatePrompt(SHARED, "refOther2", "Organisation name", "y", null),
                    prompt(LINE_1, "1 Synthetic Street")))
                    .containsExactly(problem("prompts[0].promptRef", "refOrg", "refOther1"),
                            problem("prompts[1].promptRef", "refOrg", "refOther2"),
                            problem("prompts[1].id", null, SHARED.toString()));
        }
    }

    @Nested
    @DisplayName("One-of: the chosen child unwrapped")
    class OneOf {

        @Test
        void problems_with_the_other_child_chosen_should_be_empty() {
            assertThat(problems(List.of(prompt(TEXT, "text"), prompt(NAME, "A Name"), prompt(SECOND, "second"))))
                    .isEmpty();
        }

        @Test
        void problems_with_no_child_should_name_the_one_of() {
            assertThat(problems(List.of(prompt(TEXT, "text"), prompt(NAME, "A Name"))))
                    .containsExactly(problem("prompts", ONE_OF.promptRef(), null));
        }

        @Test
        void problems_with_two_children_should_name_the_second() {
            assertThat(problems(with(complete(), prompt(SECOND, "second"))))
                    .containsExactly(problem("prompts[3].id", null, id(32).toString()));
        }

        @Test
        void problems_with_the_one_of_sent_whole_should_name_it() {
            assertThat(problems(with(complete(), prompt(ONE_OF, "whole"))))
                    .containsExactly(problem("prompts[3].id", null, id(15).toString()));
        }
    }

    @Nested
    @DisplayName("Repeats and required prompts")
    class RepeatsAndRequired {

        @Test
        void problems_with_a_repeat_without_multiple_allowed_should_name_the_repeat() {
            assertThat(problems(with(complete(), prompt(DATE, "2026-12-02"), prompt(DATE, "2026-12-03"))))
                    .containsExactly(problem("prompts[4].id", null, id(13).toString()));
        }

        @Test
        void problems_with_a_repeat_with_multiple_allowed_should_be_empty() {
            assertThat(problems(with(complete(), prompt(NOTE, "one"), prompt(NOTE, "two")))).isEmpty();
        }

        @Test
        void problems_with_a_required_prompt_missing_should_name_it() {
            assertThat(problems(List.of(prompt(NAME, "A Name"), prompt(FIRST, "first"))))
                    .containsExactly(problem("prompts", TEXT.promptRef(), null));
        }

        @Test
        void problems_with_required_prompts_missing_in_an_optional_branch_should_be_empty() {
            assertThat(PromptCheck.problems(2, line(List.of()), NOTEPAD, true, HEARING_DATE)).isEmpty();
        }

        @Test
        void problems_with_an_optional_prompt_missing_should_be_empty() {
            assertThat(problems(complete())).isEmpty();
        }

        @Test
        void problems_with_a_hidden_prompt_sent_should_be_empty() {
            assertThat(problems(with(complete(), new TemplatePrompt(id(16), "refHidden", "Hidden", "x", null))))
                    .isEmpty();
        }

        @Test
        void problems_with_prompts_out_of_order_should_be_empty() {
            assertThat(problems(List.of(prompt(FIRST, "first"), prompt(NAME, "A Name"), prompt(TEXT, "text"))))
                    .isEmpty();
        }

        @Test
        void problems_with_several_faults_should_name_them_in_prompt_order_then_the_missing() {
            assertThat(problems(List.of(prompt(DATE, "2026-12-02"), new TemplatePrompt(id(99), "r", "l", "v", null),
                    prompt(DATE, "2026-12-03"))))
                    .extracting(TemplateProblem::field)
                    .containsExactly("prompts[1].id", "prompts[2].id", "prompts", "prompts", "prompts");
        }
    }

    @Nested
    @DisplayName("A choice with no type, resolved as a plain choice")
    class TypeLess {

        private final NotepadDefinition.PromptChoice untyped = choice(id(17), null, true, false, List.of(),
                List.of(part(id(41), true)));
        private final NotepadDefinition notepad = new NotepadDefinition(DEFINITION, false, null, false, false,
                List.of(untyped), List.of());

        @Test
        void problems_with_a_choice_with_no_type_sent_whole_should_be_empty() {
            assertThat(PromptCheck.problems(2, line(List.of(prompt(untyped, "value"))), notepad, false,
                    HEARING_DATE)).isEmpty();
        }

        @Test
        void problems_with_a_required_choice_with_no_type_missing_should_name_it() {
            assertThat(PromptCheck.problems(2, line(List.of()), notepad, false, HEARING_DATE))
                    .containsExactly(problem("prompts", untyped.promptRef(), null));
        }
    }
}

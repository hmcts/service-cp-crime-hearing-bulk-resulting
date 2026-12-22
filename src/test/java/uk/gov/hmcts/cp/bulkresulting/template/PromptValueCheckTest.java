package uk.gov.hmcts.cp.bulkresulting.template;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.HEARING_DATE;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.id;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;

class PromptValueCheckTest {

    private static final UUID DEFINITION = id(1);
    private static final UUID CODE = id(11);
    private static final List<String> LIST = List.of("Alpha", "Bravo", "Charlie");
    private static final NotepadDefinition.PromptPart WEEKS = unit("Weeks", "1", "12");
    private static final NotepadDefinition.PromptPart DAYS = unit("Days", null, null);
    private static final NotepadDefinition.PromptPart HOURS = unit("Hours", "", "");

    private static NotepadDefinition.PromptPart unit(final String label, final String min, final String max) {
        return new NotepadDefinition.PromptPart(null, null, label, null, null, false, null, null, min, max);
    }

    /** A prompt choice of the type, with every optional attribute left unset. */
    private static Choice choice(final String type) {
        return new Choice(type);
    }

    /** Builds a prompt choice for one case. */
    private static final class Choice {
        private final String type;
        private String minLength;
        private String maxLength;
        private String minValue;
        private String maxValue;
        private List<String> listValues = List.of();
        private boolean multipleAllowed;
        private boolean futureDate;
        private boolean hiddenChoice;
        private Integer durationSequence;
        private List<NotepadDefinition.PromptPart> parts = List.of();

        Choice(final String type) {
            this.type = type;
        }

        Choice length(final String min, final String max) {
            this.minLength = min;
            this.maxLength = max;
            return this;
        }

        Choice value(final String min, final String max) {
            this.minValue = min;
            this.maxValue = max;
            return this;
        }

        Choice fixedList(final List<String> values) {
            this.listValues = values;
            return this;
        }

        Choice multiple() {
            this.multipleAllowed = true;
            return this;
        }

        Choice future() {
            this.futureDate = true;
            return this;
        }

        Choice hidden() {
            this.hiddenChoice = true;
            return this;
        }

        Choice sequence(final Integer sequence) {
            this.durationSequence = sequence;
            return this;
        }

        Choice children(final NotepadDefinition.PromptPart... units) {
            this.parts = List.of(units);
            return this;
        }

        NotepadDefinition.PromptChoice build() {
            return new NotepadDefinition.PromptChoice(CODE.toString(), "ref", "Label", type, hiddenChoice, false,
                    multipleAllowed, listValues, minLength, maxLength, minValue, maxValue, futureDate,
                    durationSequence, parts);
        }
    }

    private static List<TemplateProblem> check(final Choice choice, final String value) {
        return check(choice.build(), new TemplatePrompt(CODE, "ref", "Label", value, null));
    }

    private static List<TemplateProblem> check(final NotepadDefinition.PromptChoice choice,
                                               final TemplatePrompt... prompts) {
        final NotepadDefinition notepad = new NotepadDefinition(DEFINITION, false, null, false, false,
                List.of(choice), List.of());
        final TemplateLine line = new TemplateLine(id(100), List.of(), DEFINITION, "SC", "Label", null, "F", null,
                null, List.of(prompts));
        return PromptValueCheck.problems(4, line, notepad, HEARING_DATE);
    }

    private static TemplateProblem refused(final String type, final String value) {
        return new TemplateProblem(4, TemplateCheck.PROMPT_VALUE, "prompts[0].value", type, value, HEARING_DATE);
    }

    @Nested
    @DisplayName("TXT and HCROOM: non-empty text within its lengths")
    class FreeText {

        @ParameterizedTest
        @ValueSource(strings = {"TXT", "HCROOM"})
        void problems_with_text_within_its_lengths_should_be_empty(final String type) {
            assertThat(check(choice(type).length("2", "5"), "abcde")).isEmpty();
            assertThat(check(choice(type).length("2", "5"), "ab")).isEmpty();
            assertThat(check(choice(type), "any length of text at all")).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"TXT", "HCROOM"})
        void problems_with_text_out_of_its_lengths_should_refuse_it(final String type) {
            assertThat(check(choice(type).length("2", "5"), "abcdef")).containsExactly(refused(type, "abcdef"));
            assertThat(check(choice(type).length("2", "5"), "a")).containsExactly(refused(type, "a"));
        }

        @Test
        void problems_with_empty_text_should_refuse_it() {
            assertThat(check(choice("TXT"), "")).containsExactly(refused("TXT", ""));
        }

        @Test
        void problems_with_no_value_should_refuse_it() {
            assertThat(check(choice("TXT"), null)).containsExactly(refused("TXT", null));
        }

        @Test
        void problems_with_a_bound_that_is_not_a_number_should_not_bound() {
            assertThat(check(choice("TXT").length("x", "y"), "abc")).isEmpty();
        }
    }

    @Nested
    @DisplayName("INT and INTM: an integer within its values")
    class Integers {

        @ParameterizedTest
        @ValueSource(strings = {"INT", "INTM"})
        void problems_with_an_integer_within_its_values_should_be_empty(final String type) {
            assertThat(check(choice(type).value("1", "10"), "1")).isEmpty();
            assertThat(check(choice(type).value("1", "10"), "10")).isEmpty();
            assertThat(check(choice(type), "123456")).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"5.5", "abc", "", "0", "11", "1e2"})
        void problems_with_a_value_that_is_not_an_integer_within_its_values_should_refuse_it(final String value) {
            assertThat(check(choice("INT").value("1", "10"), value)).containsExactly(refused("INT", value));
        }

        @Test
        void problems_with_numeric_bounds_sent_as_decimals_should_bound() {
            assertThat(check(choice("INTM").value("1.0", "10.0"), "11")).containsExactly(refused("INTM", "11"));
        }
    }

    @Nested
    @DisplayName("CURR: a decimal with two places within its values")
    class Currency {

        @ParameterizedTest
        @ValueSource(strings = {"12.50", "0.00", "99.99"})
        void problems_with_two_places_within_its_values_should_be_empty(final String value) {
            assertThat(check(choice("CURR").value("0", "99.99"), value)).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"12.5", "12", "12.500", "£12.50", "100.00", "abc"})
        void problems_with_another_form_or_out_of_its_values_should_refuse_it(final String value) {
            assertThat(check(choice("CURR").value("0", "99.99"), value)).containsExactly(refused("CURR", value));
        }
    }

    @Nested
    @DisplayName("DATE: an ISO date, after the hearing date when a future date")
    class Dates {

        @Test
        void problems_with_an_iso_date_should_be_empty() {
            assertThat(check(choice("DATE"), "2026-11-30")).isEmpty();
            assertThat(check(choice("DATE"), "2028-02-29")).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"01/12/2026", "2026-13-01", "2026-12-1", "tomorrow", "2026-02-30", "2026-04-31",
            "2026-00-10", "2026-12-00", "2026-02-29"})
        void problems_with_a_value_that_is_not_an_iso_date_should_refuse_it(final String value) {
            assertThat(check(choice("DATE"), value)).containsExactly(refused("DATE", value));
        }

        @Test
        void problems_with_a_future_date_after_the_hearing_date_should_be_empty() {
            assertThat(check(choice("DATE").future(), "2026-12-02")).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"2026-12-01", "2026-11-30"})
        void problems_with_a_future_date_on_or_before_the_hearing_date_should_refuse_it(final String value) {
            assertThat(check(choice("DATE").future(), value)).containsExactly(refused("DATE", value));
        }
    }

    @Nested
    @DisplayName("TIME: H:mm or HH:mm")
    class Times {

        @ParameterizedTest
        @ValueSource(strings = {"0:00", "9:30", "09:30", "23:59", "00:00", "19:05"})
        void problems_with_a_time_should_be_empty(final String value) {
            assertThat(check(choice("TIME"), value)).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"24:00", "9:5", "09:60", "930", "9.30", "009:30", ""})
        void problems_with_a_value_that_is_not_a_time_should_refuse_it(final String value) {
            assertThat(check(choice("TIME"), value)).containsExactly(refused("TIME", value));
        }
    }

    @Nested
    @DisplayName("BOOLEAN and YESBOX: true or false")
    class Booleans {

        @ParameterizedTest
        @ValueSource(strings = {"BOOLEAN", "YESBOX"})
        void problems_with_true_or_false_should_be_empty(final String type) {
            assertThat(check(choice(type), "true")).isEmpty();
            assertThat(check(choice(type), "false")).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"BOOLEAN", "YESBOX"})
        void problems_with_another_value_should_refuse_it(final String type) {
            assertThat(check(choice(type), "yes")).containsExactly(refused(type, "yes"));
        }
    }

    @Nested
    @DisplayName("DURATION: integer and unit pairs")
    class Durations {

        private Choice duration() {
            return choice("DURATION").children(WEEKS, DAYS, HOURS);
        }

        @ParameterizedTest
        @ValueSource(strings = {"3 Weeks", "1 Weeks", "12 Weeks", "5000 Days", "0 Days", "7 Hours"})
        void problems_with_one_pair_within_its_unit_should_be_empty(final String value) {
            assertThat(check(duration(), value)).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"0 Weeks", "13 Weeks", "-1 Days", "3 Months", "Weeks 3", "3", "3  Weeks",
            "3 weeks", "1.5 Days", "", "3 Weeks "})
        void problems_with_a_pair_out_of_its_unit_or_malformed_should_refuse_it(final String value) {
            assertThat(check(duration(), value)).containsExactly(refused("DURATION", value));
        }

        @Test
        void problems_with_two_pairs_without_multiple_allowed_should_refuse_it() {
            assertThat(check(duration(), "3 Weeks 2 Days")).containsExactly(refused("DURATION", "3 Weeks 2 Days"));
        }

        @Test
        void problems_with_a_trailing_space_after_two_pairs_should_refuse_it() {
            assertThat(check(duration().multiple(), "3 Weeks 2 Days "))
                    .containsExactly(refused("DURATION", "3 Weeks 2 Days "));
        }

        @ParameterizedTest
        @ValueSource(strings = {"3 ", "3  "})
        void problems_with_a_unit_whose_label_is_null_or_empty_should_never_match_it(final String value) {
            assertThat(check(choice("DURATION").children(unit(null, null, null), unit("", null, null)), value))
                    .containsExactly(refused("DURATION", value));
        }

        @Test
        void problems_with_two_pairs_with_multiple_allowed_should_be_empty() {
            assertThat(check(duration().multiple(), "3 Weeks 2 Days")).isEmpty();
        }

        @Test
        void problems_with_two_pairs_one_out_of_its_unit_should_refuse_it() {
            assertThat(check(duration().multiple(), "13 Weeks 2 Days"))
                    .containsExactly(refused("DURATION", "13 Weeks 2 Days"));
        }

        @Test
        void problems_with_a_unit_whose_label_has_a_space_should_be_empty() {
            assertThat(check(choice("DURATION").children(unit("Working Days", null, null)), "4 Working Days"))
                    .isEmpty();
        }

        @Test
        void problems_with_duration_sequence_2_and_999_should_be_empty() {
            assertThat(check(duration().sequence(2), "999 Days")).isEmpty();
        }

        @Test
        void problems_with_duration_sequence_2_and_1000_should_refuse_it() {
            assertThat(check(duration().sequence(2), "1000 Days")).containsExactly(refused("DURATION", "1000 Days"));
        }

        @Test
        void problems_with_another_duration_sequence_and_1000_should_be_empty() {
            assertThat(check(duration().sequence(1), "1000 Days")).isEmpty();
        }
    }

    @Nested
    @DisplayName("Fixed lists")
    class FixedLists {

        @Test
        void problems_with_a_fixl_value_of_the_list_should_be_empty() {
            assertThat(check(choice("FIXL").fixedList(LIST), "Bravo")).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"Delta", "bravo", "Alpha###Bravo", ""})
        void problems_with_a_fixl_value_not_of_the_list_should_refuse_it(final String value) {
            assertThat(check(choice("FIXL").fixedList(LIST), value)).containsExactly(refused("FIXL", value));
        }

        /** A FIXL prompt reference data sends with no list is its fault: nothing passes, so enforce refuses it. */
        @ParameterizedTest
        @ValueSource(strings = {"Bravo", "Any text"})
        void problems_with_a_fixl_prompt_that_has_no_list_should_refuse_every_value(final String value) {
            assertThat(check(choice("FIXL"), value)).containsExactly(refused("FIXL", value));
        }

        @ParameterizedTest
        @ValueSource(strings = {"Bravo", "The user's own text"})
        void problems_with_a_fixlo_value_of_the_list_or_own_text_should_be_empty(final String value) {
            assertThat(check(choice("FIXLO").fixedList(LIST), value)).isEmpty();
        }

        @Test
        void problems_with_an_empty_fixlo_value_should_refuse_it() {
            assertThat(check(choice("FIXLO").fixedList(LIST), "")).containsExactly(refused("FIXLO", ""));
        }

        @ParameterizedTest
        @ValueSource(strings = {"Alpha", "Alpha###Charlie", "Charlie###Bravo###Alpha"})
        void problems_with_fixlm_values_of_the_list_should_be_empty(final String value) {
            assertThat(check(choice("FIXLM").fixedList(LIST), value)).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"Alpha###Alpha", "Alpha###Delta", "Alpha######Bravo", "Alpha###", ""})
        void problems_with_fixlm_values_repeated_or_not_of_the_list_should_refuse_them(final String value) {
            assertThat(check(choice("FIXLM").fixedList(LIST), value)).containsExactly(refused("FIXLM", value));
        }

        @ParameterizedTest
        @ValueSource(strings = {"Alpha", "Alpha###The user's own text", "Own one###Own two"})
        void problems_with_fixlom_texts_should_be_empty(final String value) {
            assertThat(check(choice("FIXLOM").fixedList(LIST), value)).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"Alpha######Bravo", "###Alpha", ""})
        void problems_with_an_empty_fixlom_text_should_refuse_it(final String value) {
            assertThat(check(choice("FIXLOM").fixedList(LIST), value)).containsExactly(refused("FIXLOM", value));
        }
    }

    @Nested
    @DisplayName("Hidden, unknown types, parts and children")
    class Others {

        @Test
        void problems_with_a_hidden_type_should_take_the_value_as_sent() {
            assertThat(check(choice("HIDDEN"), "")).isEmpty();
        }

        @Test
        void problems_with_a_hidden_choice_should_take_the_value_as_sent() {
            assertThat(check(choice("INT").hidden(), "not a number")).isEmpty();
        }

        @Test
        void problems_with_a_type_not_in_the_table_should_not_check_the_value() {
            assertThat(check(choice("RESULT"), "anything")).isEmpty();
        }

        @Test
        void problems_with_a_choice_with_no_type_should_not_check_the_value() {
            assertThat(check(choice(null), "anything")).isEmpty();
            assertThat(check(choice(null).children(WEEKS), "anything")).isEmpty();
            assertThat(check(choice(null).build(), new TemplatePrompt(CODE, "ref", "Label", "", "Welsh"))).isEmpty();
        }

        @Test
        void problems_with_a_one_of_child_with_no_type_should_not_check_the_value() {
            final NotepadDefinition.PromptPart untyped = new NotepadDefinition.PromptPart(id(32).toString(), "refU",
                    "Untyped", null, null, false, null, null, null, null);
            final NotepadDefinition.PromptChoice oneOf = new NotepadDefinition.PromptChoice(id(15).toString(),
                    "refOneOf", "One of", "ONEOF", false, true, false, List.of(), null, null, null, null, false,
                    null, List.of(untyped));

            assertThat(check(oneOf, new TemplatePrompt(id(32), "refU", "Untyped", "", "Welsh"))).isEmpty();
        }

        @Test
        void problems_with_a_prompt_the_definition_does_not_hold_should_be_empty() {
            assertThat(check(choice("INT").build(), new TemplatePrompt(id(99), "ref", "Label", "x", null))).isEmpty();
        }

        @Test
        void problems_with_address_parts_should_check_them_as_text() {
            final NotepadDefinition.PromptPart line1 = new NotepadDefinition.PromptPart(id(21).toString(), "refL1",
                    "Address line 1", "TXT", "AddressLine1", true, null, "14", null, null);
            final NotepadDefinition.PromptChoice address = new NotepadDefinition.PromptChoice(id(14).toString(),
                    "refAddress", "Address", "NAMEADDRESS", false, true, false, List.of(), null, null, null, null,
                    false, null, List.of(line1));

            assertThat(check(address, new TemplatePrompt(id(21), "refL1", "Address line 1", "1 Synthetic St", null)))
                    .isEmpty();
            assertThat(check(address, new TemplatePrompt(id(21), "refL1", "Address line 1", "11 Synthetic St",
                    null))).containsExactly(refused("NAMEADDRESS", "11 Synthetic St"));
            assertThat(check(address, new TemplatePrompt(id(21), "refL1", "Address line 1", "", null)))
                    .containsExactly(refused("NAMEADDRESS", ""));
        }

        @Test
        void problems_with_address_parts_sharing_the_addresss_code_should_check_each_by_its_own_bounds() {
            final NotepadDefinition.PromptPart name = new NotepadDefinition.PromptPart(id(14).toString(), "refName",
                    "Name", "TXT", "OrganisationName", true, null, "40", null, null);
            final NotepadDefinition.PromptPart postCode = new NotepadDefinition.PromptPart(id(14).toString(),
                    "refPost", "Post code", "TXT", "PostCode", true, null, "8", null, null);
            final NotepadDefinition.PromptChoice address = new NotepadDefinition.PromptChoice(id(14).toString(),
                    "refAddress", "Address", "NAMEADDRESS", false, true, false, List.of(), null, null, null, null,
                    false, null, List.of(name, postCode));

            assertThat(check(address, new TemplatePrompt(id(14), "refName", "Name", "Synthetic Magistrates Court",
                    null))).isEmpty();
            assertThat(check(address, new TemplatePrompt(id(14), "refPost", "Post code", "ZZ99 9ZZZZ", null)))
                    .containsExactly(refused("NAMEADDRESS", "ZZ99 9ZZZZ"));
        }

        @Test
        void problems_with_a_one_of_child_should_check_it_by_its_own_type() {
            final NotepadDefinition.PromptPart number = new NotepadDefinition.PromptPart(id(31).toString(), "refN",
                    "Number", "INT", null, false, null, null, "1", "5");
            final NotepadDefinition.PromptChoice oneOf = new NotepadDefinition.PromptChoice(id(15).toString(),
                    "refOneOf", "One of", "ONEOF", false, true, false, List.of(), null, null, null, null, false,
                    null, List.of(number));

            assertThat(check(oneOf, new TemplatePrompt(id(31), "refN", "Number", "3", null))).isEmpty();
            assertThat(check(oneOf, new TemplatePrompt(id(31), "refN", "Number", "6", null)))
                    .containsExactly(refused("INT", "6"));
        }

        @Test
        void problems_with_several_prompts_should_name_each_invalid_value_in_prompt_order() {
            final NotepadDefinition.PromptChoice integer = choice("INT").build();

            assertThat(check(integer, new TemplatePrompt(CODE, "ref", "Label", "1", null),
                    new TemplatePrompt(CODE, "ref", "Label", "x", null),
                    new TemplatePrompt(CODE, "ref", "Label", "y", null)))
                    .extracting(TemplateProblem::field).containsExactly("prompts[1].value", "prompts[2].value");
        }
    }

    @Nested
    @DisplayName("welshValue: checked only where the prompt has one")
    class Welsh {

        private List<TemplateProblem> welsh(final Choice choice, final String value, final String welshValue) {
            return check(choice.build(), new TemplatePrompt(CODE, "ref", "Label", value, welshValue));
        }

        @Test
        void problems_with_no_welsh_value_should_be_empty() {
            assertThat(welsh(choice("TXT").length(null, "5"), "abc", null)).isEmpty();
        }

        @Test
        void problems_with_a_welsh_text_within_its_lengths_should_be_empty() {
            assertThat(welsh(choice("TXT").length(null, "5"), "abc", "abcd")).isEmpty();
        }

        @Test
        void problems_with_a_welsh_text_out_of_its_lengths_should_name_the_welsh_value() {
            assertThat(welsh(choice("TXT").length(null, "5"), "abc", "abcdef")).containsExactly(new TemplateProblem(
                    4, TemplateCheck.PROMPT_VALUE, "prompts[0].welshValue", "TXT", "abcdef", HEARING_DATE));
        }

        @Test
        void problems_with_a_welsh_value_of_a_fixed_list_should_take_it_as_sent() {
            assertThat(welsh(choice("FIXL").fixedList(LIST), "Alpha", "Alffa")).isEmpty();
        }
    }

    @Nested
    @DisplayName("One-of children judged by their own type, fixed list, units and future date; hidden choices taken as sent")
    class OneOfChildren {

        private static final UUID CHILD_CODE = id(33);

        private static NotepadDefinition.PromptPart child(final String type, final List<String> fixedList,
                                                          final boolean multipleAllowed, final boolean futureDate,
                                                          final Integer durationSequence,
                                                          final List<NotepadDefinition.PromptPart> units) {
            return new NotepadDefinition.PromptPart(CHILD_CODE.toString(), "refC", "Child", type, null, false, null, null,
                    null, null, fixedList, multipleAllowed, futureDate, durationSequence, units);
        }

        private static NotepadDefinition.PromptChoice oneOf(final boolean hiddenChoice,
                                                            final NotepadDefinition.PromptPart part) {
            return new NotepadDefinition.PromptChoice(id(15).toString(), "refOneOf", "One of", "ONEOF", hiddenChoice,
                    true, false, List.of(), null, null, null, null, false, null, List.of(part));
        }

        private static List<TemplateProblem> chosen(final NotepadDefinition.PromptPart part, final String value) {
            return check(oneOf(false, part), new TemplatePrompt(CHILD_CODE, "refC", "Child", value, null));
        }

        @ParameterizedTest
        @ValueSource(strings = {"Alpha", "Charlie"})
        void problems_with_a_fixl_child_value_of_its_list_should_be_empty(final String value) {
            assertThat(chosen(child("FIXL", LIST, false, false, null, List.of()), value)).isEmpty();
        }

        @Test
        void problems_with_a_fixl_child_value_not_of_its_list_should_refuse_it() {
            assertThat(chosen(child("FIXL", LIST, false, false, null, List.of()), "Delta"))
                    .containsExactly(refused("FIXL", "Delta"));
        }

        @Test
        void problems_with_fixlm_child_values_of_its_list_should_be_empty() {
            assertThat(chosen(child("FIXLM", LIST, false, false, null, List.of()), "Alpha###Charlie")).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"Alpha###Delta", "Alpha###Alpha"})
        void problems_with_fixlm_child_values_repeated_or_not_of_its_list_should_refuse_them(final String value) {
            assertThat(chosen(child("FIXLM", LIST, false, false, null, List.of()), value))
                    .containsExactly(refused("FIXLM", value));
        }

        @ParameterizedTest
        @ValueSource(strings = {"3 Weeks", "12 Weeks", "40 Days"})
        void problems_with_a_duration_child_of_its_units_should_be_empty(final String value) {
            assertThat(chosen(child("DURATION", List.of(), false, false, null, List.of(WEEKS, DAYS)), value)).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"13 Weeks", "3 Months", "3 Weeks 2 Days", "Weeks"})
        void problems_with_a_duration_child_out_of_its_units_should_refuse_it(final String value) {
            assertThat(chosen(child("DURATION", List.of(), false, false, null, List.of(WEEKS, DAYS)), value))
                    .containsExactly(refused("DURATION", value));
        }

        @Test
        void problems_with_several_pairs_in_a_duration_child_allowing_them_should_be_empty() {
            assertThat(chosen(child("DURATION", List.of(), true, false, null, List.of(WEEKS, DAYS)), "3 Weeks 2 Days"))
                    .isEmpty();
        }

        @Test
        void problems_with_a_duration_child_of_sequence_two_should_refuse_an_amount_of_a_thousand() {
            assertThat(chosen(child("DURATION", List.of(), false, false, 2, List.of(DAYS)), "999 Days")).isEmpty();
            assertThat(chosen(child("DURATION", List.of(), false, false, 2, List.of(DAYS)), "1000 Days"))
                    .containsExactly(refused("DURATION", "1000 Days"));
        }

        @Test
        void problems_with_a_future_date_child_after_the_hearing_date_should_be_empty() {
            assertThat(chosen(child("DATE", List.of(), false, true, null, List.of()), "2026-12-02")).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"2026-11-30", "2026-12-01"})
        void problems_with_a_future_date_child_not_after_the_hearing_date_should_refuse_it(final String value) {
            assertThat(chosen(child("DATE", List.of(), false, true, null, List.of()), value))
                    .containsExactly(refused("DATE", value));
        }

        @Test
        void problems_with_a_past_date_in_a_date_child_that_is_not_a_future_date_should_be_empty() {
            assertThat(chosen(child("DATE", List.of(), false, false, null, List.of()), "2026-11-30")).isEmpty();
        }

        @Test
        void problems_with_a_child_of_a_hidden_one_of_should_take_the_value_as_sent() {
            final NotepadDefinition.PromptChoice hiddenOneOf = oneOf(true, child("INT", List.of(), false, false, null,
                    List.of()));

            assertThat(check(hiddenOneOf, new TemplatePrompt(CHILD_CODE, "refC", "Child", "not a number", null))).isEmpty();
        }

        @Test
        void problems_with_a_part_of_a_hidden_address_should_take_the_value_as_sent() {
            final NotepadDefinition.PromptPart line1 = new NotepadDefinition.PromptPart(id(21).toString(), "refL1",
                    "Address line 1", "TXT", "AddressLine1", true, null, "14", null, null);
            final NotepadDefinition.PromptChoice hiddenAddress = new NotepadDefinition.PromptChoice(id(14).toString(),
                    "refAddress", "Address", "NAMEADDRESS", true, true, false, List.of(), null, null, null, null,
                    false, null, List.of(line1));

            assertThat(check(hiddenAddress, new TemplatePrompt(id(21), "refL1", "Address line 1", "11 Synthetic St",
                    null))).isEmpty();
        }
    }
}

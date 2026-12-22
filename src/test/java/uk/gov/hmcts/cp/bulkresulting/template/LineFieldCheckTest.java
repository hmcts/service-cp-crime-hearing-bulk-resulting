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
import org.junit.jupiter.params.provider.EnumSource;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

class LineFieldCheckTest {

    private static final UUID DEFINITION = id(1);
    private static final UUID AUTO = id(7);
    private static final UUID OTHER_AUTO = id(8);

    private static final ResultDefinitionFacts FACTS = new ResultDefinitionFacts(DEFINITION, "WDN", "Withdrawn",
            ResultLevel.OFFENCE, "F", "N", List.of("BulkResulting"), false);

    private static TemplateLine line(final String shortCode, final String label, final ResultLevel level,
                                     final String category, final Boolean nonStandalone, final UUID auto) {
        return new TemplateLine(id(100), List.of(), DEFINITION, shortCode, label, level, category, nonStandalone,
                auto, List.of());
    }

    private static TemplateLine matching() {
        return line("WDN", "Withdrawn", ResultLevel.OFFENCE, "F", null, null);
    }

    private static NotepadDefinition notepad(final UUID resultDefinitionId, final boolean nonStandalone,
                                             final UUID auto) {
        return new NotepadDefinition(resultDefinitionId, nonStandalone, auto, false, false, List.of(), List.of());
    }

    private static List<TemplateProblem> problems(final TemplateLine line, final ResultDefinitionFacts facts,
                                                  final NotepadDefinition notepad) {
        return LineFieldCheck.problems(3, line, facts, notepad, HEARING_DATE);
    }

    private static TemplateProblem difference(final String field, final String expected, final String sent) {
        return new TemplateProblem(3, TemplateCheck.LINE_FIELD, field, expected, sent, HEARING_DATE);
    }

    @Nested
    @DisplayName("Against the result definition (read 1)")
    class AgainstDefinition {

        @Test
        void problems_with_a_matching_line_should_be_empty() {
            assertThat(problems(matching(), FACTS, notepad(DEFINITION, false, null))).isEmpty();
        }

        @Test
        void problems_with_another_short_code_should_name_it() {
            assertThat(problems(line("WDNX", "Withdrawn", ResultLevel.OFFENCE, "F", null, null), FACTS,
                    notepad(DEFINITION, false, null))).containsExactly(difference("shortCode", "WDN", "WDNX"));
        }

        @Test
        void problems_with_another_label_should_name_it() {
            assertThat(problems(line("WDN", "Withdrawn (amended)", ResultLevel.OFFENCE, "F", null, null), FACTS,
                    notepad(DEFINITION, false, null)))
                    .containsExactly(difference("resultLabel", "Withdrawn", "Withdrawn (amended)"));
        }

        @ParameterizedTest
        @EnumSource(value = ResultLevel.class, names = {"CASE", "DEFENDANT"})
        void problems_with_another_level_should_name_it(final ResultLevel level) {
            assertThat(problems(line("WDN", "Withdrawn", level, "F", null, null), FACTS,
                    notepad(DEFINITION, false, null)))
                    .containsExactly(difference("level", "OFFENCE", level.name()));
        }

        @ParameterizedTest
        @EnumSource(ResultLevel.class)
        void problems_with_each_level_matching_its_definition_should_be_empty(final ResultLevel level) {
            final ResultDefinitionFacts facts = new ResultDefinitionFacts(DEFINITION, "WDN", "Withdrawn", level,
                    "F", "N", List.of("BulkResulting"), false);

            assertThat(problems(line("WDN", "Withdrawn", level, "F", null, null), facts,
                    notepad(DEFINITION, false, null))).isEmpty();
        }

        @Test
        void problems_with_another_category_should_name_it() {
            assertThat(problems(line("WDN", "Withdrawn", ResultLevel.OFFENCE, "A", null, null), FACTS,
                    notepad(DEFINITION, false, null))).containsExactly(difference("category", "F", "A"));
        }

        @Test
        void problems_with_every_field_different_should_name_each_in_field_order() {
            assertThat(problems(line("X", "Y", ResultLevel.CASE, "Z", true, AUTO), FACTS,
                    notepad(DEFINITION, false, null)))
                    .extracting(TemplateProblem::field)
                    .containsExactly("shortCode", "resultLabel", "level", "category", "nonStandaloneAncillaryResult",
                            "autoPopulateBooleanResult");
        }
    }

    @Nested
    @DisplayName("Against the notepad definition (read 2)")
    class AgainstNotepad {

        @Test
        void problems_with_non_standalone_absent_and_false_in_reference_data_should_be_empty() {
            assertThat(problems(line("WDN", "Withdrawn", ResultLevel.OFFENCE, "F", null, null), FACTS,
                    notepad(DEFINITION, false, null))).isEmpty();
        }

        @Test
        void problems_with_non_standalone_false_sent_and_false_in_reference_data_should_be_empty() {
            assertThat(problems(line("WDN", "Withdrawn", ResultLevel.OFFENCE, "F", false, null), FACTS,
                    notepad(DEFINITION, false, null))).isEmpty();
        }

        @Test
        void problems_with_non_standalone_true_sent_and_true_in_reference_data_should_be_empty() {
            assertThat(problems(line("WDN", "Withdrawn", ResultLevel.OFFENCE, "F", true, null), FACTS,
                    notepad(DEFINITION, true, null))).isEmpty();
        }

        @Test
        void problems_with_non_standalone_absent_and_true_in_reference_data_should_name_it() {
            assertThat(problems(matching(), FACTS, notepad(DEFINITION, true, null)))
                    .containsExactly(difference("nonStandaloneAncillaryResult", "true", "false"));
        }

        @Test
        void problems_with_non_standalone_true_sent_and_false_in_reference_data_should_name_it() {
            assertThat(problems(line("WDN", "Withdrawn", ResultLevel.OFFENCE, "F", true, null), FACTS,
                    notepad(DEFINITION, false, null)))
                    .containsExactly(difference("nonStandaloneAncillaryResult", "false", "true"));
        }

        @Test
        void problems_with_auto_populate_absent_on_both_should_be_empty() {
            assertThat(problems(matching(), FACTS, notepad(DEFINITION, false, null))).isEmpty();
        }

        @Test
        void problems_with_auto_populate_naming_the_same_id_should_be_empty() {
            assertThat(problems(line("WDN", "Withdrawn", ResultLevel.OFFENCE, "F", null, AUTO), FACTS,
                    notepad(DEFINITION, false, AUTO))).isEmpty();
        }

        @Test
        void problems_with_auto_populate_naming_another_id_should_name_it() {
            assertThat(problems(line("WDN", "Withdrawn", ResultLevel.OFFENCE, "F", null, OTHER_AUTO), FACTS,
                    notepad(DEFINITION, false, AUTO)))
                    .containsExactly(difference("autoPopulateBooleanResult", AUTO.toString(), OTHER_AUTO.toString()));
        }

        @Test
        void problems_with_auto_populate_sent_and_absent_in_reference_data_should_name_it() {
            assertThat(problems(line("WDN", "Withdrawn", ResultLevel.OFFENCE, "F", null, AUTO), FACTS,
                    notepad(DEFINITION, false, null)))
                    .containsExactly(difference("autoPopulateBooleanResult", null, AUTO.toString()));
        }

        @Test
        void problems_with_auto_populate_absent_and_in_reference_data_should_name_it() {
            assertThat(problems(matching(), FACTS, notepad(DEFINITION, false, AUTO)))
                    .containsExactly(difference("autoPopulateBooleanResult", AUTO.toString(), null));
        }
    }

    @Nested
    @DisplayName("A notepad definition that is not the line's")
    class NotTheLines {

        @Test
        void problems_with_a_notepad_for_another_definition_should_name_result_definition_id() {
            assertThat(problems(matching(), FACTS, notepad(id(2), true, AUTO)))
                    .containsExactly(difference("resultDefinitionId", id(2).toString(), DEFINITION.toString()));
        }

        @Test
        void problems_with_a_notepad_naming_no_definition_should_name_result_definition_id() {
            assertThat(problems(matching(), FACTS, NotepadDefinition.none()))
                    .containsExactly(difference("resultDefinitionId", null, DEFINITION.toString()));
        }

        @Test
        void problems_with_a_notepad_for_another_definition_should_still_compare_the_read_1_fields() {
            assertThat(problems(line("X", "Withdrawn", ResultLevel.OFFENCE, "F", null, null), FACTS,
                    notepad(id(2), false, null)))
                    .extracting(TemplateProblem::field).containsExactly("shortCode", "resultDefinitionId");
        }

        @Test
        void comparable_with_the_lines_own_notepad_should_be_true() {
            assertThat(LineFieldCheck.comparable(matching(), notepad(DEFINITION, false, null))).isTrue();
        }

        @Test
        void comparable_with_a_notepad_for_another_definition_should_be_false() {
            assertThat(LineFieldCheck.comparable(matching(), notepad(id(2), false, null))).isFalse();
        }

        @Test
        void comparable_with_a_notepad_naming_no_definition_should_be_false() {
            assertThat(LineFieldCheck.comparable(matching(), NotepadDefinition.none())).isFalse();
        }
    }
}

package uk.gov.hmcts.cp.bulkresulting.template;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.HEARING_DATE;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.bulk;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.definition;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.id;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.line;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

class BulkGuardsTest {

    private static TemplateProblem notBulk(final int index) {
        return new TemplateProblem(index, TemplateCheck.NOT_BULK_RESULT, "resultDefinitionId", null,
                id(index + 1).toString(), HEARING_DATE);
    }

    @Nested
    @DisplayName("NOT_BULK_RESULT (FR-013)")
    class NotBulk {

        @Test
        void problems_with_no_definition_on_the_date_should_name_the_line_and_the_date() {
            final List<TemplateProblem> problems = BulkGuards.problems(List.of(line(id(1), "WDN")), Map.of(),
                    HEARING_DATE);

            assertThat(problems).containsExactly(notBulk(0));
            assertThat(problems.getFirst().hearingDate()).isEqualTo(HEARING_DATE);
        }

        @Test
        void problems_with_no_result_definition_id_should_name_the_line_with_no_sent_value() {
            final TemplateLine line = new TemplateLine(id(100), List.of(), null, "WDN", "Label WDN", ResultLevel.OFFENCE,
                    "F", null, null, List.of());

            assertThat(BulkGuards.problems(List.of(line), Map.of(id(1), bulk(id(1), "WDN")), HEARING_DATE))
                    .containsExactly(new TemplateProblem(0, TemplateCheck.NOT_BULK_RESULT, "resultDefinitionId", null,
                            null, HEARING_DATE));
        }

        @ParameterizedTest
        @ValueSource(strings = {"BulkResulting", "bulkresulting", "BULKRESULTING", " BulkResulting "})
        void problems_with_the_bulk_group_case_ignored_and_trimmed_should_be_empty(final String group) {
            assertThat(BulkGuards.problems(List.of(line(id(1), "WDN")),
                    Map.of(id(1), definition(id(1), "WDN", "N", List.of("Other", group))), HEARING_DATE)).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"BulkResultingExtra", "NotBulkResulting", "Bulk Resulting", ""})
        void problems_with_the_bulk_group_only_as_a_substring_should_name_the_line(final String group) {
            assertThat(BulkGuards.problems(List.of(line(id(1), "WDN")),
                    Map.of(id(1), definition(id(1), "WDN", "N", List.of(group))), HEARING_DATE))
                    .containsExactly(notBulk(0));
        }

        @Test
        void problems_with_no_group_should_name_the_line() {
            assertThat(BulkGuards.problems(List.of(line(id(1), "WDN")),
                    Map.of(id(1), definition(id(1), "WDN", null, List.of())), HEARING_DATE))
                    .containsExactly(notBulk(0));
        }

        @Test
        void problems_with_lines_in_and_out_of_the_group_should_name_only_those_out_in_line_order() {
            final List<TemplateProblem> problems = BulkGuards.problems(
                    List.of(line(id(1), "WDN"), line(id(2), "XYZ"), line(id(3), "TEXT"), line(id(4), "ABC")),
                    Map.of(id(1), bulk(id(1), "WDN"), id(2), definition(id(2), "XYZ", "N", List.of("Other")),
                            id(3), bulk(id(3), "TEXT")),
                    HEARING_DATE);

            assertThat(problems).containsExactly(notBulk(1), notBulk(3));
        }
    }

    @Nested
    @DisplayName("FINANCIAL_RESULT (FR-013)")
    class Financial {

        @ParameterizedTest
        @ValueSource(strings = {"Y", "y"})
        void problems_with_a_financial_result_should_name_the_line(final String financial) {
            assertThat(BulkGuards.problems(List.of(line(id(1), "FO")),
                    Map.of(id(1), definition(id(1), "FO", financial, List.of("BulkResulting"))), HEARING_DATE))
                    .containsExactly(new TemplateProblem(0, TemplateCheck.FINANCIAL_RESULT, "resultDefinitionId",
                            null, id(1).toString(), HEARING_DATE));
        }

        @ParameterizedTest
        @ValueSource(strings = {"N", "n", "YES", ""})
        void problems_with_a_result_that_is_not_financial_should_be_empty(final String financial) {
            assertThat(BulkGuards.problems(List.of(line(id(1), "WDN")),
                    Map.of(id(1), definition(id(1), "WDN", financial, List.of("BulkResulting"))), HEARING_DATE))
                    .isEmpty();
        }

        @Test
        void problems_with_no_financial_flag_should_be_empty() {
            assertThat(BulkGuards.problems(List.of(line(id(1), "WDN")),
                    Map.of(id(1), definition(id(1), "WDN", null, List.of("BulkResulting"))), HEARING_DATE))
                    .isEmpty();
        }

        @Test
        void problems_with_a_financial_result_out_of_the_group_should_name_both_in_check_order() {
            assertThat(BulkGuards.problems(List.of(line(id(1), "FO")),
                    Map.of(id(1), definition(id(1), "FO", "Y", List.of("Other"))), HEARING_DATE))
                    .extracting(TemplateProblem::check)
                    .containsExactly(TemplateCheck.NOT_BULK_RESULT, TemplateCheck.FINANCIAL_RESULT);
        }
    }
}

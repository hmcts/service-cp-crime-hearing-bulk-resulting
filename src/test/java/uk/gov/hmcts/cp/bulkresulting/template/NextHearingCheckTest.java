package uk.gov.hmcts.cp.bulkresulting.template;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.HEARING_DATE;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.bulk;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.id;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.line;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NextHearingCheckTest {

    @Nested
    @DisplayName("Next-hearing lines (FR-014, NEXT_HEARING_RESULT)")
    class NextHearing {

        @ParameterizedTest
        @ValueSource(strings = {"AECB", "NEXH", "NHMC", "NHCCS", "aecb", "Nexh", "nhmc", "nhCCs"})
        void problems_with_a_sent_next_hearing_short_code_should_name_the_line(final String shortCode) {
            final List<TemplateProblem> problems = NextHearingCheck.problems(
                    List.of(line(id(1), "WDN"), line(id(2), shortCode)),
                    Map.of(id(1), bulk(id(1), "WDN")), HEARING_DATE);

            assertThat(problems).containsExactly(new TemplateProblem(1, TemplateCheck.NEXT_HEARING_RESULT,
                    "shortCode", null, shortCode, HEARING_DATE));
        }

        @ParameterizedTest
        @ValueSource(strings = {"AECB", "NEXH", "NHMC", "NHCCS", "nhccs"})
        void problems_with_a_definition_of_a_next_hearing_short_code_should_name_the_line(final String shortCode) {
            final List<TemplateProblem> problems = NextHearingCheck.problems(List.of(line(id(1), "OTHER")),
                    Map.of(id(1), bulk(id(1), shortCode)), HEARING_DATE);

            assertThat(problems).containsExactly(new TemplateProblem(0, TemplateCheck.NEXT_HEARING_RESULT,
                    "shortCode", shortCode, "OTHER", HEARING_DATE));
        }

        @Test
        void problems_with_several_next_hearing_lines_should_name_only_those_in_line_order() {
            final List<TemplateProblem> problems = NextHearingCheck.problems(
                    List.of(line(id(1), "AECB"), line(id(2), "WDN"), line(id(3), "NEXH"), line(id(4), "TEXT")),
                    Map.of(id(1), bulk(id(1), "AECB"), id(2), bulk(id(2), "WDN"), id(3), bulk(id(3), "NEXH")),
                    HEARING_DATE);

            assertThat(problems).extracting(TemplateProblem::lineIndex).containsExactly(0, 2);
            assertThat(problems).extracting(TemplateProblem::check)
                    .containsOnly(TemplateCheck.NEXT_HEARING_RESULT);
        }
    }

    @Nested
    @DisplayName("Other lines")
    class Others {

        @Test
        void problems_with_no_next_hearing_line_should_be_empty() {
            assertThat(NextHearingCheck.problems(List.of(line(id(1), "WDN"), line(id(2), "TEXT")),
                    Map.of(id(1), bulk(id(1), "WDN")), HEARING_DATE)).isEmpty();
        }

        @Test
        void problems_with_a_short_code_only_containing_a_next_hearing_code_should_be_empty() {
            assertThat(NextHearingCheck.problems(List.of(line(id(1), "AECBX"), line(id(2), "XNEXH")),
                    Map.of(id(1), bulk(id(1), "NHMC2")), HEARING_DATE)).isEmpty();
        }

        @Test
        void problems_with_a_line_naming_no_definition_should_judge_its_sent_short_code_alone() {
            final List<TemplateProblem> problems = NextHearingCheck.problems(
                    List.of(line(null, "WDN"), line(null, "aecb")), Map.of(id(1), bulk(id(1), "AECB")), HEARING_DATE);

            assertThat(problems).containsExactly(new TemplateProblem(1, TemplateCheck.NEXT_HEARING_RESULT,
                    "shortCode", null, "aecb", HEARING_DATE));
        }

        @Test
        void problems_with_no_lines_should_be_empty() {
            assertThat(NextHearingCheck.problems(List.of(), Map.of(), HEARING_DATE)).isEmpty();
        }
    }
}

package uk.gov.hmcts.cp.bulkresulting.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

class TemplateLinkCheckTest {

    private static final UUID A = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000001");
    private static final UUID B = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000002");
    private static final UUID C = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000003");
    private static final UUID D = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000004");
    private static final UUID UNKNOWN = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000009");
    private static final LocalDate HEARING_DATE = LocalDate.of(2026, 12, 1);

    private static TemplateLine line(final UUID id, final UUID... children) {
        return new TemplateLine(id, List.of(children), null, null, null, null, null, null, null, null);
    }

    @Nested
    @DisplayName("Intact (003 FR-015, TEMPLATE_LINK)")
    class Intact {

        @Test
        void intact_with_no_lines_should_be_true() {
            assertThat(TemplateLinkCheck.intact(List.of())).isTrue();
        }

        @Test
        void intact_with_lines_and_no_links_should_be_true() {
            assertThat(TemplateLinkCheck.intact(List.of(line(A), line(B)))).isTrue();
        }

        @Test
        void intact_with_a_tree_of_links_should_be_true() {
            assertThat(TemplateLinkCheck.intact(List.of(line(A, B, C), line(B), line(C)))).isTrue();
        }

        @Test
        void intact_with_a_chain_of_links_should_be_true() {
            assertThat(TemplateLinkCheck.intact(List.of(line(C), line(B, C), line(A, B)))).isTrue();
        }

        @Test
        void intact_with_lines_carrying_no_id_and_no_link_should_be_true() {
            assertThat(TemplateLinkCheck.intact(List.of(line(null), line(null), line(A)))).isTrue();
        }
    }

    @Nested
    @DisplayName("Broken: no link is guessed (004 FR-026a)")
    class Broken {

        @Test
        void intact_with_two_lines_sharing_an_id_should_be_false() {
            assertThat(TemplateLinkCheck.intact(List.of(line(A), line(A)))).isFalse();
        }

        @Test
        void intact_with_a_link_naming_no_line_should_be_false() {
            assertThat(TemplateLinkCheck.intact(List.of(line(A, UNKNOWN), line(B)))).isFalse();
        }

        @Test
        void intact_with_a_line_under_two_parents_should_be_false() {
            assertThat(TemplateLinkCheck.intact(List.of(line(A, C), line(B, C), line(C)))).isFalse();
        }

        @Test
        void intact_with_a_line_linked_to_itself_should_be_false() {
            assertThat(TemplateLinkCheck.intact(List.of(line(A, A)))).isFalse();
        }

        @Test
        void intact_with_a_cycle_should_be_false() {
            assertThat(TemplateLinkCheck.intact(List.of(line(A, B), line(B, C), line(C, A)))).isFalse();
        }
    }

    private static TemplateProblem link(final int lineIndex, final String field, final UUID sent) {
        return new TemplateProblem(lineIndex, TemplateCheck.TEMPLATE_LINK, field, null, sent.toString(),
                HEARING_DATE);
    }

    static Stream<List<TemplateLine>> templates() {
        return Stream.of(List.of(), List.of(line(A), line(B)), List.of(line(A, B, C), line(B), line(C)),
                List.of(line(C), line(B, C), line(A, B)), List.of(line(null), line(null), line(A)),
                List.of(line(A), line(A)), List.of(line(A, UNKNOWN), line(B)),
                List.of(line(A, C), line(B, C), line(C)), List.of(line(A, A)),
                List.of(line(A, B), line(B, C), line(C, A)), List.of(line(A, B), line(B, A), line(C, D), line(D)),
                List.of(line(null, A), line(A)));
    }

    @Nested
    @DisplayName("Problems: each broken link named by line index and field (003 FR-015, FR-017)")
    class Problems {

        @Test
        void problems_with_intact_links_should_be_empty() {
            assertThat(TemplateLinkCheck.problems(List.of(line(A, B, C), line(B), line(C, D), line(D)),
                    HEARING_DATE)).isEmpty();
        }

        @Test
        void problems_with_a_repeated_line_id_should_name_the_repeat() {
            assertThat(TemplateLinkCheck.problems(List.of(line(A), line(B), line(A)), HEARING_DATE))
                    .containsExactly(link(2, "lineId", A));
        }

        @Test
        void problems_with_a_link_naming_no_line_should_name_the_link() {
            assertThat(TemplateLinkCheck.problems(List.of(line(A, B, UNKNOWN), line(B)), HEARING_DATE))
                    .containsExactly(link(0, "childLineIds[1]", UNKNOWN));
        }

        @Test
        void problems_with_a_second_parent_should_name_its_link() {
            assertThat(TemplateLinkCheck.problems(List.of(line(A, C), line(B, D, C), line(C), line(D)),
                    HEARING_DATE)).containsExactly(link(1, "childLineIds[1]", C));
        }

        @Test
        void problems_with_a_line_linked_to_itself_should_name_the_link() {
            assertThat(TemplateLinkCheck.problems(List.of(line(B), line(A, A)), HEARING_DATE))
                    .containsExactly(link(1, "childLineIds[0]", A));
        }

        @Test
        void problems_with_a_cycle_should_name_it_once_on_its_first_line() {
            assertThat(TemplateLinkCheck.problems(List.of(line(D), line(A, B), line(B, C), line(C, A)),
                    HEARING_DATE)).containsExactly(link(1, "childLineIds[0]", B));
        }

        @Test
        void problems_with_two_cycles_should_name_each() {
            assertThat(TemplateLinkCheck.problems(List.of(line(A, B), line(B, A), line(C, D), line(D, C)),
                    HEARING_DATE)).containsExactly(link(0, "childLineIds[0]", B), link(2, "childLineIds[0]", D));
        }

        @Test
        void problems_with_several_faults_should_name_them_in_line_order() {
            assertThat(TemplateLinkCheck.problems(List.of(line(A, UNKNOWN), line(B, C), line(A), line(D, C),
                    line(C)), HEARING_DATE)).containsExactly(link(0, "childLineIds[0]", UNKNOWN),
                    link(2, "lineId", A), link(3, "childLineIds[0]", C));
        }

        @ParameterizedTest
        @MethodSource("uk.gov.hmcts.cp.bulkresulting.template.TemplateLinkCheckTest#templates")
        void intact_should_be_true_exactly_when_there_is_no_problem(final List<TemplateLine> lines) {
            assertThat(TemplateLinkCheck.intact(lines))
                    .isEqualTo(TemplateLinkCheck.problems(lines, HEARING_DATE).isEmpty());
        }
    }
}

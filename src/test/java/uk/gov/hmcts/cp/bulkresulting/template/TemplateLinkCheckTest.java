package uk.gov.hmcts.cp.bulkresulting.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

class TemplateLinkCheckTest {

    private static final UUID A = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000001");
    private static final UUID B = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000002");
    private static final UUID C = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000003");
    private static final UUID UNKNOWN = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000009");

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
}

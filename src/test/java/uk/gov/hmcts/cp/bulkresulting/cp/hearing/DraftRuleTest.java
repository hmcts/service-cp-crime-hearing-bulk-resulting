package uk.gov.hmcts.cp.bulkresulting.cp.hearing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;

/**
 * The draft rule (004 plan.md, Draft rule; decided 18 Dec 2026): the one classification of hearing's
 * draft answer that the search and the pipeline share.
 */
class DraftRuleTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String LINES = "{\"99999999-9999-4999-8999-000000000001\":"
            + "{\"resultLineId\":\"99999999-9999-4999-8999-000000000001\"}}";

    private static HearingDraft classify(final String body) {
        return DraftAnswerParser.classify(MAPPER.readTree(body));
    }

    @Nested
    @DisplayName("An empty draft is no draft, with its version")
    class EmptyDraft {

        static Stream<Arguments> empty() {
            return Stream.of(
                    Arguments.of("{\"version\":4,\"resultLines\":{}}", 4),
                    Arguments.of("{\"version\":4}", 4),
                    Arguments.of("{\"version\":7,\"hearingId\":\"x\",\"targets\":[{\"targetId\":\"t\"}]}", 7),
                    Arguments.of("{\"version\":1,\"resultLines\":{},\"relations\":[],\"__metadata__\":{}}", 1),
                    Arguments.of("{\"version\":0,\"resultLines\":{}}", 0));
        }

        @ParameterizedTest
        @MethodSource("empty")
        void classify_an_integer_version_with_no_result_lines_should_be_no_draft_with_that_version(
                final String body, final int version) {
            assertThat(classify(body)).isEqualTo(new HearingDraft.None(version));
        }
    }

    @Nested
    @DisplayName("Every other shape, unchanged")
    class Unchanged {

        @ParameterizedTest
        @ValueSource(strings = {"{\"targets\":[]}", "{\"targets\":[{\"targetId\":\"t\"}]}"})
        void classify_the_targets_shape_should_be_no_draft_at_version_0(final String body) {
            assertThat(classify(body)).isEqualTo(new HearingDraft.None(0));
        }

        @ParameterizedTest
        @ValueSource(ints = {1, 3, 12})
        void classify_an_integer_version_with_result_lines_should_be_a_draft_with_that_version(final int version) {
            assertThat(classify("{\"version\":" + version + ",\"resultLines\":" + LINES + "}"))
                    .isEqualTo(new HearingDraft.Versioned(version));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"version\":4,\"resultLines\":[]}", "{\"version\":4,\"resultLines\":null}",
            "{\"version\":4,\"resultLines\":\"x\"}"})
        void classify_an_integer_version_with_result_lines_neither_absent_nor_an_empty_object_should_be_a_draft(
                final String body) {
            // Only resultLines absent or an empty object is an empty draft (plan.md, Draft rule).
            assertThat(classify(body)).isEqualTo(new HearingDraft.Versioned(4));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"body\":\"H4sIAAAAAAAA\",\"__metadata__\":{\"compressed\":true}}",
            "{\"body\":\"x\",\"__metadata__\":{},\"resultLines\":{}}"})
        void classify_the_compressed_form_should_be_a_draft_that_is_not_bulks(final String body) {
            assertThat(classify(body)).isEqualTo(new HearingDraft.NotBulks());
        }

        @ParameterizedTest
        @ValueSource(strings = {"null", "{}", "[]", "{\"version\":\"3\",\"resultLines\":{}}",
            "{\"version\":2.5,\"resultLines\":{}}", "{\"version\":null}", "{\"version\":99999999999}",
            "{\"targets\":{}}", "{\"body\":\"x\"}", "{\"other\":1}"})
        void classify_an_unusable_answer_should_fail_with_a_bad_response(final String body) {
            assertThatThrownBy(() -> classify(body)).isInstanceOfSatisfying(CpDependencyException.class,
                    failure -> assertThat(failure.getKind()).isEqualTo(CpDependencyException.Kind.BAD_RESPONSE));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"version\":-1,\"resultLines\":{}}",
            "{\"version\":-1,\"resultLines\":" + LINES + "}", "{\"version\":-2147483648}", "{\"version\":2147483647,\"resultLines\":{}}",
            "{\"version\":2147483647,\"resultLines\":" + LINES + "}"})
        void classify_a_version_below_0_or_at_the_largest_int_should_fail_with_a_bad_response(final String body) {
            assertThatThrownBy(() -> classify(body)).isInstanceOfSatisfying(CpDependencyException.class,
                    failure -> assertThat(failure.getKind()).isEqualTo(CpDependencyException.Kind.BAD_RESPONSE));
        }

        @Test
        void classify_the_largest_usable_version_should_be_a_draft_with_that_version() {
            assertThat(classify("{\"version\":2147483646,\"resultLines\":" + LINES + "}"))
                    .isEqualTo(new HearingDraft.Versioned(Integer.MAX_VALUE - 1));
        }
    }
}

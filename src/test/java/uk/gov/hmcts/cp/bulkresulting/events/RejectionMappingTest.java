package uk.gov.hmcts.cp.bulkresulting.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.BULK;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.DAY;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.HEARING;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import uk.gov.hmcts.cp.bulkresulting.events.RejectionMapping.AllTargetsShared;
import uk.gov.hmcts.cp.bulkresulting.events.RejectionMapping.Park;
import uk.gov.hmcts.cp.bulkresulting.events.RejectionMapping.Settle;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId.CommandStep;

/** The rejection rows of 005's outcome table (FR-012), for every (type, code, step). */
class RejectionMappingTest {

    private static final String MANAGE = "event=manage-results-failed";

    private static CorrelationId id(final CommandStep step, final int attempt) {
        return new CorrelationId(BULK, HEARING, DAY, attempt, step, null);
    }

    private static String detail(final CommandStep step, final int attempt, final String event) {
        return "step=" + step.token() + ";attempt=" + attempt + ";" + event;
    }

    @Nested
    @DisplayName("manage-results-failed")
    class ManageResultsFailed {

        @ParameterizedTest
        @CsvSource({"SAVE, 101", "SAVE, 102", "SHARE, 101", "SHARE, 102"})
        void map_a_version_conflict_should_park_conflict_pending(final CommandStep step, final String code) {
            assertThat(RejectionMapping.map(OutcomeEventName.MANAGE_RESULTS_FAILED, id(step, 1), "VERSION", code))
                    .isEqualTo(new Park("CONFLICT_PENDING", detail(step, 1, MANAGE)));
        }

        @ParameterizedTest
        @CsvSource({"SAVE, 201, SAVE_RESULTS_NOT_PERMITTED", "SAVE, 202, SHARE_NOT_PERMITTED",
            "SAVE, 206, HEARING_LOCKED", "SHARE, 201, SAVE_RESULTS_NOT_PERMITTED",
            "SHARE, 202, SHARE_NOT_PERMITTED", "SHARE, 206, HEARING_LOCKED"})
        void map_a_mapped_state_should_be_not_eligible_with_the_errors_name_and_the_pair_for_telemetry(
                final CommandStep step, final String code, final String failureCode) {
            assertThat(RejectionMapping.map(OutcomeEventName.MANAGE_RESULTS_FAILED, id(step, 2), "STATE", code))
                    .isEqualTo(new Settle("NOT_ELIGIBLE", failureCode, detail(step, 2, MANAGE), "STATE", code));
        }

        @Test
        void map_state_207_on_a_save_should_be_an_unrecognised_hearing_error_keeping_the_pair() {
            assertThat(RejectionMapping.map(OutcomeEventName.MANAGE_RESULTS_FAILED, id(CommandStep.SAVE, 1), "STATE",
                    "207")).isEqualTo(new Settle("TECHNICAL_FAILURE", "UNRECOGNISED_HEARING_ERROR",
                    detail(CommandStep.SAVE, 1, MANAGE) + ";type=STATE;code=207", null, null));
        }

        @Test
        void map_state_207_on_a_share_should_be_left_to_the_207_rule() {
            assertThat(RejectionMapping.map(OutcomeEventName.MANAGE_RESULTS_FAILED, id(CommandStep.SHARE, 1), "STATE",
                    "207")).isEqualTo(new AllTargetsShared());
        }

        @ParameterizedTest
        @CsvSource({"SAVE, STATE, 999", "SHARE, STATE, 101", "SHARE, VERSION, 201", "SAVE, VERSION, 207",
            "SAVE, OTHER, 101", "SHARE, state, 201", "SAVE, version, 101"})
        void map_any_other_pair_should_be_an_unrecognised_hearing_error_keeping_the_pair_in_the_detail(
                final CommandStep step, final String type, final String code) {
            assertThat(RejectionMapping.map(OutcomeEventName.MANAGE_RESULTS_FAILED, id(step, 1), type, code))
                    .isEqualTo(new Settle("TECHNICAL_FAILURE", "UNRECOGNISED_HEARING_ERROR",
                            detail(step, 1, MANAGE) + ";type=" + type + ";code=" + code, null, null));
        }

        @Test
        void map_a_pair_not_storable_should_be_an_unrecognised_hearing_error_without_it() {
            assertThat(RejectionMapping.map(OutcomeEventName.MANAGE_RESULTS_FAILED, id(CommandStep.SAVE, 1), null,
                    null)).isEqualTo(new Settle("TECHNICAL_FAILURE", "UNRECOGNISED_HEARING_ERROR",
                    detail(CommandStep.SAVE, 1, MANAGE), null, null));
        }

        @Test
        void map_a_type_not_storable_should_keep_only_the_code_stored() {
            assertThat(RejectionMapping.map(OutcomeEventName.MANAGE_RESULTS_FAILED, id(CommandStep.SHARE, 1), null,
                    "201")).isEqualTo(new Settle("TECHNICAL_FAILURE", "UNRECOGNISED_HEARING_ERROR",
                    detail(CommandStep.SHARE, 1, MANAGE) + ";code=201", null, null));
        }

        @Test
        void map_a_code_not_storable_should_keep_only_the_type_stored() {
            assertThat(RejectionMapping.map(OutcomeEventName.MANAGE_RESULTS_FAILED, id(CommandStep.SHARE, 1), "STATE",
                    null)).isEqualTo(new Settle("TECHNICAL_FAILURE", "UNRECOGNISED_HEARING_ERROR",
                    detail(CommandStep.SHARE, 1, MANAGE) + ";type=STATE", null, null));
        }
    }

    @Nested
    @DisplayName("isMappedPair: only a pair the outcome table maps is logged (FR-025)")
    class MappedPair {

        @ParameterizedTest
        @CsvSource({"SAVE, VERSION, 101", "SAVE, VERSION, 102", "SHARE, VERSION, 101", "SHARE, VERSION, 102",
            "SAVE, STATE, 201", "SAVE, STATE, 202", "SAVE, STATE, 206", "SHARE, STATE, 201", "SHARE, STATE, 202",
            "SHARE, STATE, 206", "SHARE, STATE, 207"})
        void is_mapped_pair_a_pair_the_table_maps_should_be_true(final CommandStep step, final String type,
                                                                 final String code) {
            assertThat(RejectionMapping.isMappedPair(OutcomeEventName.MANAGE_RESULTS_FAILED, id(step, 1), type, code))
                    .isTrue();
        }

        @ParameterizedTest
        @CsvSource({"SAVE, STATE, 207", "SAVE, STATE, 999", "SHARE, STATE, 101", "SHARE, VERSION, 201",
            "SAVE, VERSION, 207", "SAVE, OTHER, 101", "SHARE, state, 201", "SAVE, version, 101"})
        void is_mapped_pair_any_other_pair_should_be_false(final CommandStep step, final String type,
                                                           final String code) {
            assertThat(RejectionMapping.isMappedPair(OutcomeEventName.MANAGE_RESULTS_FAILED, id(step, 1), type, code))
                    .isFalse();
        }

        @Test
        void is_mapped_pair_a_code_not_storable_should_be_false() {
            assertThat(RejectionMapping.isMappedPair(OutcomeEventName.MANAGE_RESULTS_FAILED, id(CommandStep.SHARE, 1),
                    "STATE", null)).isFalse();
        }

        @Test
        void is_mapped_pair_a_type_not_storable_should_be_false() {
            assertThat(RejectionMapping.isMappedPair(OutcomeEventName.MANAGE_RESULTS_FAILED, id(CommandStep.SHARE, 1),
                    null, "201")).isFalse();
        }

        @ParameterizedTest
        @EnumSource(value = OutcomeEventName.class, names = "MANAGE_RESULTS_FAILED",
                mode = EnumSource.Mode.EXCLUDE)
        void is_mapped_pair_an_event_other_than_manage_results_failed_should_be_false(final OutcomeEventName name) {
            assertThat(RejectionMapping.isMappedPair(name, id(CommandStep.SHARE, 1), "STATE", "201")).isFalse();
        }
    }

    @Test
    void map_share_results_failed_should_be_not_eligible_share_results_failed() {
        assertThat(RejectionMapping.map(OutcomeEventName.SHARE_RESULTS_FAILED, id(CommandStep.SHARE, 2), null, null))
                .isEqualTo(new Settle("NOT_ELIGIBLE", "SHARE_RESULTS_FAILED",
                        detail(CommandStep.SHARE, 2, "event=share-results-failed"), null, null));
    }

    @Test
    void map_results_validation_failed_should_be_validation_failed() {
        assertThat(RejectionMapping.map(OutcomeEventName.RESULTS_VALIDATION_FAILED, id(CommandStep.SHARE, 1), null,
                null)).isEqualTo(new Settle("VALIDATION_FAILED", "RESULTS_VALIDATION_FAILED",
                detail(CommandStep.SHARE, 1, "event=results-validation-failed"), null, null));
    }

    @ParameterizedTest
    @EnumSource(value = OutcomeEventName.class, names = {"DRAFT_RESULT_SAVED", "DEFENDANT_ATTENDANCE_UPDATED",
        "HEARING_RESULTED_SUCCESS"})
    void map_an_event_that_is_not_a_rejection_should_be_refused(final OutcomeEventName name) {
        assertThatThrownBy(() -> RejectionMapping.map(name, id(CommandStep.SHARE, 1), null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

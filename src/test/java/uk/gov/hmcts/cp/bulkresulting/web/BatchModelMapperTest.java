package uk.gov.hmcts.cp.bulkresulting.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.AttendanceType;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchDetail;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchHearing;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchHearingStatus;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchHearingStep;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchList;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchStatus;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSubmission;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSummary;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.NotTakenBatchHearing;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.TakenBatchHearing;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.TemplateValidationMode;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchDataCorruptedException;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchSummaryView;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchView;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitRequestRefusedException;

@DisplayName("The support reads' models (003 FR-026, FR-027)")
class BatchModelMapperTest {

    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000001");
    private static final UUID HOLDER = UUID.fromString("b0000000-0000-4000-8000-000000000002");
    private static final String REFERENCE = "f0000000-0000-4000-8000-000000000009";
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID USER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID H1 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final UUID H2 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000002");
    private static final UUID H3 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000003");
    private static final UUID CASE = UUID.fromString("cccccccc-0000-4000-8000-000000000001");
    private static final Instant CREATED = Instant.parse("2026-12-01T09:00:00Z");
    private static final Instant CHANGED = Instant.parse("2026-12-01T09:05:00Z");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);

    private static BatchView.Row pending() {
        return new BatchView.Row(H1, "PENDING", List.of(CASE), null, null, null, CHANGED);
    }

    private static BatchView.Row failed() {
        return new BatchView.Row(H2, "TECHNICAL_FAILURE", List.of(), null, "SHARE_SENT", "SYNTHETIC_CODE", CHANGED);
    }

    private static BatchView.Row notTaken() {
        return new BatchView.Row(H3, "NOT_TAKEN", List.of(CASE), HOLDER, null, null, CHANGED);
    }

    private static BatchView batch(final String status, final String attendance, final String mode,
                                   final List<BatchView.Row> rows) {
        return new BatchView(BULK, REFERENCE, CREATED, USER, COURT, DAY, status, attendance, mode,
                List.of("WDN", "TEXT"), 3, 1, rows);
    }

    @Nested
    @DisplayName("GET /batches/{bulkId}")
    class Detail {

        @Test
        void detail_should_map_the_batch_and_each_row_to_its_variant() {
            final BatchDetail detail = BatchModelMapper.toDetail(batch("IN_PROGRESS", "IN_PERSON", "log-only",
                    List.of(pending(), failed(), notTaken())));

            final List<BatchHearing> rows = List.of(
                    new TakenBatchHearing(H1, BatchHearingStatus.PENDING, null, List.of(CASE), null, CHANGED),
                    new TakenBatchHearing(H2, BatchHearingStatus.TECHNICAL_FAILURE, BatchHearingStep.SHARE_SENT,
                            List.of(), "SYNTHETIC_CODE", CHANGED),
                    new NotTakenBatchHearing(H3, NotTakenBatchHearing.StatusEnum.NOT_TAKEN, List.of(CASE), HOLDER,
                            CHANGED));
            assertThat(detail).isEqualTo(new BatchDetail(BULK, CREATED, USER, COURT, DAY, BatchStatus.IN_PROGRESS,
                    AttendanceType.IN_PERSON, TemplateValidationMode.LOG_ONLY, List.of("WDN", "TEXT"), 2, 1, rows));
        }

        @ParameterizedTest
        @EnumSource(BatchHearingStatus.class)
        void detail_should_map_every_taken_row_status_the_contract_defines(final BatchHearingStatus status) {
            assertThat(BatchModelMapper.toDetail(batch("COMPLETED", "BY_VIDEO", "off", List.of(
                    new BatchView.Row(H1, status.getValue(), List.of(), null, null, null, CHANGED)))).getHearings())
                    .containsExactly(new TakenBatchHearing(H1, status, null, List.of(), null, CHANGED));
        }

        @ParameterizedTest
        @EnumSource(BatchStatus.class)
        void detail_should_map_every_batch_status_the_contract_defines(final BatchStatus status) {
            assertThat(BatchModelMapper.toDetail(batch(status.getValue(), "NOT_PRESENT", "enforce", List.of()))
                    .getStatus()).isEqualTo(status);
        }

        @ParameterizedTest(name = "{0} {1}")
        @CsvSource({
            "bulk_resulting.status, SLOTS_UNAVAILABLE, IN_PERSON, enforce, PENDING, , a value the contract does not define",
            "bulk_resulting.status, , IN_PERSON, enforce, PENDING, , no value",
            "bulk_resulting.attendance_type, IN_PROGRESS, SOMETIMES, enforce, PENDING, , a value the contract does not define",
            "bulk_resulting.template_validation_mode, IN_PROGRESS, IN_PERSON, strict, PENDING, , a value the contract does not define",
            "bulk_resulting.template_validation_mode, IN_PROGRESS, IN_PERSON, , PENDING, , no value",
            "bulk_resulting_hearing.status, IN_PROGRESS, IN_PERSON, enforce, SLOTS_UNAVAILABLE, , a value the contract does not define",
            "bulk_resulting_hearing.status, IN_PROGRESS, IN_PERSON, enforce, , , no value",
            "bulk_resulting_hearing.step, IN_PROGRESS, IN_PERSON, enforce, PENDING, RESERVED, a value the contract does not define"})
        void detail_of_a_stored_value_the_contract_does_not_define_should_be_corrupted_naming_the_reference_and_column(
                final String column, final String status, final String attendance, final String mode,
                final String rowStatus, final String step, final String held) {
            final BatchView batch = batch(status, attendance, mode, List.of(
                    new BatchView.Row(H1, rowStatus, List.of(CASE), null, step, "SYNTHETIC_CODE", CHANGED)));

            assertCorrupted(() -> BatchModelMapper.toDetail(batch), column, column + " holds " + held);
            assertThatThrownBy(() -> BatchModelMapper.toDetail(batch))
                    .hasMessageNotContaining(BULK.toString()).hasMessageNotContaining(H1.toString())
                    .hasMessageNotContaining(CASE.toString()).hasMessageNotContaining("SYNTHETIC_CODE")
                    .hasMessageNotContaining(USER.toString());
        }

        @Test
        void detail_of_a_not_taken_row_naming_no_holder_should_be_corrupted_naming_the_column() {
            final BatchView batch = batch("IN_PROGRESS", "IN_PERSON", "enforce", List.of(
                    new BatchView.Row(H3, "NOT_TAKEN", List.of(), null, null, null, CHANGED)));

            assertCorrupted(() -> BatchModelMapper.toDetail(batch), "bulk_resulting_hearing.taken_by_bulk_id",
                    "bulk_resulting_hearing.taken_by_bulk_id holds no value for a NOT_TAKEN row");
            assertThatThrownBy(() -> BatchModelMapper.toDetail(batch)).hasMessageNotContaining(H3.toString());
        }

        @Test
        @DisplayName("A stored template line with no short code is corrupted, naming its index; never left out")
        void detail_with_a_template_line_holding_no_short_code_should_be_corrupted_naming_the_line() {
            final BatchView batch = new BatchView(BULK, REFERENCE, CREATED, USER, COURT, DAY, "IN_PROGRESS",
                    "IN_PERSON", "enforce", Arrays.asList("WDN", null, "TEXT"), 1, 0, List.of(pending()));

            assertCorrupted(() -> BatchModelMapper.toDetail(batch), "bulk_resulting.template",
                    "bulk_resulting.template line at index 1 has no shortCode");
        }

        @Test
        void detail_of_a_stored_template_that_is_not_an_array_should_be_corrupted() {
            final BatchView batch = new BatchView(BULK, REFERENCE, CREATED, USER, COURT, DAY, "IN_PROGRESS",
                    "IN_PERSON", "enforce", null, 1, 0, List.of(pending()));

            assertCorrupted(() -> BatchModelMapper.toDetail(batch), "bulk_resulting.template",
                    "bulk_resulting.template is not an array of template lines");
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"NOT_TAKEN", "PENDING"})
        void detail_of_a_row_whose_case_ids_hold_a_null_should_be_corrupted(final String rowStatus) {
            final BatchView batch = batch("IN_PROGRESS", "IN_PERSON", "enforce", List.of(new BatchView.Row(H1,
                    rowStatus, Arrays.asList(CASE, null), "NOT_TAKEN".equals(rowStatus) ? HOLDER : null, null, null,
                    CHANGED)));

            assertCorrupted(() -> BatchModelMapper.toDetail(batch), "bulk_resulting_hearing.case_ids",
                    "bulk_resulting_hearing.case_ids holds a null case id");
            assertThatThrownBy(() -> BatchModelMapper.toDetail(batch)).hasMessageNotContaining(CASE.toString());
        }

        @Test
        void detail_of_a_row_with_no_case_ids_array_should_be_corrupted() {
            final BatchView batch = batch("IN_PROGRESS", "IN_PERSON", "enforce", List.of(
                    new BatchView.Row(H1, "PENDING", null, null, null, null, CHANGED)));

            assertCorrupted(() -> BatchModelMapper.toDetail(batch), "bulk_resulting_hearing.case_ids",
                    "bulk_resulting_hearing.case_ids holds no value");
        }

        @ParameterizedTest(name = "hearings {0}, not taken {1}")
        @CsvSource({
            "5, 2, 3", "2, 2, 0", "0, 0, 0", "2147483647, 0, 2147483647"})
        void detail_taken_count_should_be_the_hearing_count_less_the_not_taken_count(final int hearings,
                                                                                    final int notTaken,
                                                                                    final int taken) {
            final BatchDetail detail = BatchModelMapper.toDetail(new BatchView(BULK, REFERENCE, CREATED, USER, COURT,
                    DAY, "IN_PROGRESS", "IN_PERSON", "enforce", List.of("WDN"), hearings, notTaken, List.of()));

            assertThat(detail.getTakenCount()).isEqualTo(taken);
            assertThat(detail.getNotTakenCount()).isEqualTo(notTaken);
        }

        @ParameterizedTest(name = "hearings {0}, not taken {1}")
        @CsvSource({
            "2, -1, bulk_resulting.not_taken_count, bulk_resulting.not_taken_count is negative",
            "2147483647, -1, bulk_resulting.not_taken_count, bulk_resulting.not_taken_count is negative",
            "-1, 0, bulk_resulting.hearing_count, bulk_resulting.hearing_count is negative",
            "-1, -2, bulk_resulting.hearing_count, bulk_resulting.hearing_count is negative",
            "-2147483648, 1, bulk_resulting.hearing_count, bulk_resulting.hearing_count is negative",
            "0, 1, bulk_resulting.hearing_count, bulk_resulting.hearing_count is less than not_taken_count",
            "2, 3, bulk_resulting.hearing_count, bulk_resulting.hearing_count is less than not_taken_count"})
        void detail_with_a_negative_count_or_more_not_taken_than_hearings_should_be_corrupted(
                final int hearings, final int notTaken, final String column, final String reason) {
            final BatchView batch = new BatchView(BULK, REFERENCE, CREATED, USER, COURT, DAY, "IN_PROGRESS",
                    "IN_PERSON", "enforce", List.of("WDN"), hearings, notTaken, List.of(pending()));

            assertCorrupted(() -> BatchModelMapper.toDetail(batch), column, reason);
        }
    }

    /** The read is refused as corrupted, naming only the batch's reference and the column. */
    private static void assertCorrupted(final ThrowingCallable read, final String column, final String reason) {
        assertThatThrownBy(read)
                .isInstanceOfSatisfying(BatchDataCorruptedException.class, corrupted -> {
                    assertThat(corrupted.getReference()).isEqualTo(REFERENCE);
                    assertThat(corrupted.getColumn()).isEqualTo(column);
                    assertThat(corrupted.getReason()).isEqualTo(reason);
                })
                .hasMessageNotContaining(BULK.toString()).hasMessageNotContaining(USER.toString());
    }

    @Nested
    @DisplayName("GET /batches")
    class Listing {

        @Test
        void list_should_map_each_batch_in_the_order_given() {
            final UUID other = UUID.fromString("b0000000-0000-4000-8000-000000000003");

            final BatchList list = BatchModelMapper.toList(List.of(
                    new BatchSummaryView(BULK, REFERENCE, CHANGED, USER, DAY, "IN_PROGRESS", 4, 1),
                    new BatchSummaryView(other, other.toString(), CREATED, USER, DAY.minusDays(1), "REFUSED", 2, 2)));

            assertThat(list).isEqualTo(new BatchList(List.of(
                    new BatchSummary(BULK, CHANGED, USER, DAY, BatchStatus.IN_PROGRESS, 3, 1),
                    new BatchSummary(other, CREATED, USER, DAY.minusDays(1), BatchStatus.REFUSED, 0, 2))));
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource({
            "PAUSED, 3, 1, bulk_resulting.status, bulk_resulting.status holds a value the contract does not define",
            ", 3, 1, bulk_resulting.status, bulk_resulting.status holds no value",
            "IN_PROGRESS, 3, -1, bulk_resulting.not_taken_count, bulk_resulting.not_taken_count is negative",
            "IN_PROGRESS, 2147483647, -1, bulk_resulting.not_taken_count, bulk_resulting.not_taken_count is negative",
            "IN_PROGRESS, -1, 0, bulk_resulting.hearing_count, bulk_resulting.hearing_count is negative",
            "IN_PROGRESS, -2147483648, 1, bulk_resulting.hearing_count, bulk_resulting.hearing_count is negative",
            "IN_PROGRESS, 0, 1, bulk_resulting.hearing_count, bulk_resulting.hearing_count is less than not_taken_count"})
        void list_of_a_stored_value_the_contract_does_not_define_should_be_corrupted_naming_the_reference_and_column(
                final String status, final int hearings, final int notTaken, final String column,
                final String reason) {
            assertCorrupted(() -> BatchModelMapper.toList(List.of(
                    new BatchSummaryView(BULK, REFERENCE, CHANGED, USER, DAY, status, hearings, notTaken))), column,
                    reason);
        }
    }

    @Nested
    @DisplayName("POST /batches: a request missing a required field (FR-002)")
    class MissingField {

        private BatchSubmission complete() {
            return new BatchSubmission().bulkId(BULK).courtCentreId(COURT).hearingDate(DAY).hearingIds(List.of(H1));
        }

        private void assertInvalidRequest(final BatchSubmission body) {
            assertThatThrownBy(() -> BatchModelMapper.toSubmission(body))
                    .isInstanceOfSatisfying(SubmitRequestRefusedException.class, refused -> assertThat(refused.getCode())
                            .isEqualTo(SubmitRequestRefusedException.Code.INVALID_REQUEST));
        }

        @Test
        void a_request_with_no_bulk_id_should_refuse_as_an_invalid_request() {
            assertInvalidRequest(complete().bulkId(null));
        }

        @Test
        void a_request_with_no_court_centre_id_should_refuse_as_an_invalid_request() {
            assertInvalidRequest(complete().courtCentreId(null));
        }

        @Test
        void a_request_with_no_hearing_date_should_refuse_as_an_invalid_request() {
            assertInvalidRequest(complete().hearingDate(null));
        }
    }
}

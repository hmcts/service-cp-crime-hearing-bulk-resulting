package uk.gov.hmcts.cp.bulkresulting.web;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchDetail;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchHearing;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchHearingStatus;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchHearingStep;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchList;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchStatus;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSubmission;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSubmitted;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSummary;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.NotTakenBatchHearing;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.TakenBatchHearing;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.TemplateResultLine;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.TemplateValidationMode;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchStoreUnavailableException;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchSummaryView;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchView;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.Submission;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitRequestRefusedException;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitResult;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;

/**
 * Maps the generated batch models to the submit's records and back, and the support reads' records to
 * the generated models; no rule of its own, other than refusing a stored value the contract does not
 * define.
 */
final class BatchModelMapper {

    private static final String NOT_TAKEN = "NOT_TAKEN";
    private static final String BATCH_STATUS = "bulk_resulting.status";

    private BatchModelMapper() {
    }

    /**
     * The core submission, with the attendance default applied (an absent attendance is NOT_PRESENT).
     *
     * @param body the bound request
     * @return the submission
     */
    /* default */ static Submission toSubmission(final BatchSubmission body) {
        if (body.getBulkId() == null || body.getCourtCentreId() == null || body.getHearingDate() == null) {
            throw new SubmitRequestRefusedException(SubmitRequestRefusedException.Code.INVALID_REQUEST,
                    "bulkId, courtCentreId and hearingDate are required");
        }
        return new Submission(body.getBulkId(), body.getCourtCentreId(), body.getHearingDate(),
                listOrEmpty(body.getHearingIds()),
                listOrEmpty(body.getTemplate()).stream().map(BatchModelMapper::toLine).toList(),
                body.getAttendanceType() == null
                        ? AttendanceType.NOT_PRESENT
                        : AttendanceType.fromValue(body.getAttendanceType().getValue()));
    }

    /**
     * The 202 body.
     *
     * @param accepted the answer
     * @return the generated model
     */
    /* default */ static BatchSubmitted toSubmitted(final SubmitResult.Accepted accepted) {
        return new BatchSubmitted(accepted.bulkId(), accepted.takenCount(), accepted.notTakenHearingIds());
    }

    /**
     * The {@code GET /batches/{bulkId}} body: each row a {@link TakenBatchHearing}, or a
     * {@link NotTakenBatchHearing} when NOT_TAKEN. A stored value the contract does not define is never
     * mapped to another: the read fails as the batch store would (503), naming the batch's reference and
     * the column only.
     *
     * @param batch the batch as recorded
     * @return the generated model
     * @throws BatchStoreUnavailableException on a stored value the contract does not define
     */
    /* default */ static BatchDetail toDetail(final BatchView batch) {
        final String reference = batch.reference();
        return new BatchDetail(batch.bulkId(), batch.createdAt(), batch.createdBy(), batch.courtCentreId(),
                batch.hearingDate(), defined(reference, BATCH_STATUS, batch.status(), BatchStatus::fromValue),
                defined(reference, "bulk_resulting.attendance_type", batch.attendanceType(),
                        uk.gov.hmcts.cp.bulkresulting.openapi.model.AttendanceType::fromValue),
                defined(reference, "bulk_resulting.template_validation_mode", batch.templateValidationMode(),
                        TemplateValidationMode::fromValue),
                batch.resultShortCodes(), batch.takenCount(), batch.notTakenCount(),
                batch.hearings().stream().map(row -> toHearing(reference, row)).toList());
    }

    private static BatchHearing toHearing(final String reference, final BatchView.Row row) {
        final BatchHearing hearing;
        if (NOT_TAKEN.equals(row.status())) {
            if (row.takenByBulkId() == null) {
                throw undefined(reference, "bulk_resulting_hearing.taken_by_bulk_id", null);
            }
            hearing = new NotTakenBatchHearing(row.hearingId(), NotTakenBatchHearing.StatusEnum.NOT_TAKEN,
                    row.caseIds(), row.takenByBulkId(), row.updatedAt());
        } else {
            hearing = new TakenBatchHearing(row.hearingId(),
                    defined(reference, "bulk_resulting_hearing.status", row.status(), BatchHearingStatus::fromValue),
                    row.step() == null ? null
                            : defined(reference, "bulk_resulting_hearing.step", row.step(), BatchHearingStep::fromValue),
                    row.caseIds(), row.failureCode(), row.updatedAt());
        }
        return hearing;
    }

    /**
     * The {@code GET /batches} body, in the order given.
     *
     * @param batches the batches, newest first
     * @return the generated model
     * @throws BatchStoreUnavailableException on a stored status the contract does not define
     */
    /* default */ static BatchList toList(final List<BatchSummaryView> batches) {
        return new BatchList(batches.stream()
                .map(batch -> new BatchSummary(batch.bulkId(), batch.createdAt(), batch.createdBy(),
                        batch.hearingDate(),
                        defined(batch.reference(), BATCH_STATUS, batch.status(), BatchStatus::fromValue),
                        batch.takenCount(), batch.notTakenCount()))
                .toList());
    }

    /** The contract's value for a stored one, or the read's failure when the contract defines none. */
    private static <T> T defined(final String reference, final String column, final String stored,
                                 final Function<String, T> fromValue) {
        if (stored == null) {
            throw undefined(reference, column, null);
        }
        try {
            return fromValue.apply(stored);
        } catch (final IllegalArgumentException notInContract) {
            throw undefined(reference, column, notInContract);
        }
    }

    private static BatchStoreUnavailableException undefined(final String reference, final String column,
                                                            final Throwable cause) {
        return new BatchStoreUnavailableException("Batch " + reference + " holds a value the contract does not"
                + " define in " + column, cause);
    }

    private static TemplateLine toLine(final TemplateResultLine line) {
        return new TemplateLine(line.getLineId(), listOrEmpty(line.getChildLineIds()), line.getResultDefinitionId(),
                line.getShortCode(), line.getResultLabel(),
                line.getLevel() == null ? null : ResultLevel.valueOf(line.getLevel().getValue()),
                line.getCategory(), line.getNonStandaloneAncillaryResult(), line.getAutoPopulateBooleanResult(),
                listOrEmpty(line.getPrompts()).stream()
                        .map(prompt -> new TemplatePrompt(prompt.getId(), prompt.getPromptRef(), prompt.getLabel(),
                                prompt.getValue(), prompt.getWelshValue()))
                        .toList());
    }

    /** A null list is empty; a null element is refused as INVALID_REQUEST (003 FR-002), never a 500. */
    private static <T> List<T> listOrEmpty(final List<T> list) {
        if (list != null && list.stream().anyMatch(Objects::isNull)) {
            throw new SubmitRequestRefusedException(SubmitRequestRefusedException.Code.INVALID_REQUEST,
                    "A list in the request holds a null entry");
        }
        return list == null ? List.of() : list;
    }
}

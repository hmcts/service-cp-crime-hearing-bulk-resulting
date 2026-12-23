package uk.gov.hmcts.cp.bulkresulting.web;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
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
import uk.gov.hmcts.cp.bulkresulting.submit.BatchDataCorruptedException;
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
    private static final String TEMPLATE = "bulk_resulting.template";
    private static final String CASE_IDS = "bulk_resulting_hearing.case_ids";
    private static final String HEARING_COUNT = "bulk_resulting.hearing_count";
    private static final String NOT_TAKEN_COUNT = "bulk_resulting.not_taken_count";
    private static final String TAKEN_BY = "bulk_resulting_hearing.taken_by_bulk_id";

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
     * {@link NotTakenBatchHearing} when NOT_TAKEN. Data the contract does not define (an unknown status,
     * step, attendance or mode, a missing status or mode, a template that is not an array or a line with
     * no short code, a null case id, a NOT_TAKEN row with no holder, a negative hearing or not-taken
     * count, or a not-taken count above the hearing count) is never mapped to other data or left out:
     * the stored batch is corrupted and the read fails, naming the batch's reference and the column only
     * (503 {@code BATCH_DATA_CORRUPTED}; dev team decision, 22 Dec 2026). A missing step is not corrupted: no
     * step is recorded yet, so the row has none; a missing attendance reaches here as
     * {@code NOT_PRESENT} (the store reads it so). The taken count is the hearing count less the
     * not-taken count, computed here.
     *
     * @param batch the batch as recorded
     * @return the generated model
     * @throws BatchDataCorruptedException on stored data the contract does not define
     */
    /* default */ static BatchDetail toDetail(final BatchView batch) {
        final String reference = batch.reference();
        return new BatchDetail(batch.bulkId(), batch.createdAt(), batch.createdBy(), batch.courtCentreId(),
                batch.hearingDate(), defined(reference, BATCH_STATUS, batch.status(), BatchStatus::fromValue),
                defined(reference, "bulk_resulting.attendance_type", batch.attendanceType(),
                        uk.gov.hmcts.cp.bulkresulting.openapi.model.AttendanceType::fromValue),
                defined(reference, "bulk_resulting.template_validation_mode", batch.templateValidationMode(),
                        TemplateValidationMode::fromValue),
                shortCodes(reference, batch.resultShortCodes()),
                takenCount(reference, batch.hearingCount(), batch.notTakenCount()), batch.notTakenCount(),
                batch.hearings().stream().map(row -> toHearing(reference, row)).toList());
    }

    /** The template's short codes, each line having one; a template not stored as an array has none. */
    private static List<String> shortCodes(final String reference, final List<String> shortCodes) {
        if (shortCodes == null) {
            throw new BatchDataCorruptedException(reference, TEMPLATE,
                    TEMPLATE + " is not an array of template lines");
        }
        final int missing = shortCodes.indexOf(null);
        if (missing >= 0) {
            throw new BatchDataCorruptedException(reference, TEMPLATE,
                    TEMPLATE + " line at index " + missing + " has no shortCode");
        }
        return shortCodes;
    }

    /**
     * The taken count, the stored hearing count less the not-taken count, once both are 0 or more and the
     * not-taken count is not above the hearing count; so the subtraction cannot overflow.
     */
    private static int takenCount(final String reference, final int hearingCount, final int notTakenCount) {
        if (hearingCount < 0) {
            throw new BatchDataCorruptedException(reference, HEARING_COUNT, HEARING_COUNT + " is negative");
        }
        if (notTakenCount < 0) {
            throw new BatchDataCorruptedException(reference, NOT_TAKEN_COUNT, NOT_TAKEN_COUNT + " is negative");
        }
        if (notTakenCount > hearingCount) {
            throw new BatchDataCorruptedException(reference, HEARING_COUNT,
                    HEARING_COUNT + " is less than not_taken_count");
        }
        return hearingCount - notTakenCount;
    }

    /** The row's case ids, none of them null. */
    private static List<UUID> caseIds(final String reference, final List<UUID> caseIds) {
        if (caseIds == null) {
            throw new BatchDataCorruptedException(reference, CASE_IDS, CASE_IDS + " holds no value");
        }
        if (caseIds.contains(null)) {
            throw new BatchDataCorruptedException(reference, CASE_IDS, CASE_IDS + " holds a null case id");
        }
        return caseIds;
    }

    private static BatchHearing toHearing(final String reference, final BatchView.Row row) {
        final BatchHearing hearing;
        if (NOT_TAKEN.equals(row.status())) {
            if (row.takenByBulkId() == null) {
                throw new BatchDataCorruptedException(reference, TAKEN_BY,
                        TAKEN_BY + " holds no value for a NOT_TAKEN row");
            }
            hearing = new NotTakenBatchHearing(row.hearingId(), NotTakenBatchHearing.StatusEnum.NOT_TAKEN,
                    caseIds(reference, row.caseIds()), row.takenByBulkId(), row.updatedAt());
        } else {
            hearing = new TakenBatchHearing(row.hearingId(),
                    defined(reference, "bulk_resulting_hearing.status", row.status(), BatchHearingStatus::fromValue),
                    row.step() == null ? null
                            : defined(reference, "bulk_resulting_hearing.step", row.step(), BatchHearingStep::fromValue),
                    caseIds(reference, row.caseIds()), row.failureCode(), row.updatedAt());
        }
        return hearing;
    }

    /**
     * The {@code GET /batches} body, in the order given.
     *
     * @param batches the batches, newest first
     * @return the generated model
     * @throws BatchDataCorruptedException on a stored status or count the contract does not define
     */
    /* default */ static BatchList toList(final List<BatchSummaryView> batches) {
        return new BatchList(batches.stream()
                .map(batch -> new BatchSummary(batch.bulkId(), batch.createdAt(), batch.createdBy(),
                        batch.hearingDate(),
                        defined(batch.reference(), BATCH_STATUS, batch.status(), BatchStatus::fromValue),
                        takenCount(batch.reference(), batch.hearingCount(), batch.notTakenCount()),
                        batch.notTakenCount()))
                .toList());
    }

    /** The contract's value for a stored one; the stored batch is corrupted when the contract defines none. */
    private static <T> T defined(final String reference, final String column, final String stored,
                                 final Function<String, T> fromValue) {
        if (stored == null) {
            throw new BatchDataCorruptedException(reference, column, column + " holds no value");
        }
        try {
            return fromValue.apply(stored);
        } catch (final IllegalArgumentException notInContract) {
            throw new BatchDataCorruptedException(reference, column,
                    column + " holds a value the contract does not define");
        }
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

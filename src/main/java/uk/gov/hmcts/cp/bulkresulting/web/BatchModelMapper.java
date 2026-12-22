package uk.gov.hmcts.cp.bulkresulting.web;

import java.util.List;
import java.util.Objects;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchDetail;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchList;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSubmission;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSubmitted;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.TemplateResultLine;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchSummaryView;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchView;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.Submission;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitRequestRefusedException;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitResult;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;

/** Maps the generated batch models to the submit's records and back; no rule of its own. */
final class BatchModelMapper {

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
     * The {@code GET /batches/{bulkId}} body. Not built yet: the seam maps nothing.
     *
     * @param batch the batch as recorded
     * @return the generated model
     */
    /* default */ static BatchDetail toDetail(final BatchView batch) {
        return new BatchDetail();
    }

    /**
     * The {@code GET /batches} body. Not built yet: the seam maps nothing.
     *
     * @param batches the batches, newest first
     * @return the generated model
     */
    /* default */ static BatchList toList(final List<BatchSummaryView> batches) {
        return new BatchList(List.of());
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

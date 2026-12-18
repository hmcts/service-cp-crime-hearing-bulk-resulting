package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Hearing's {@code save-draft-result-v2} for one hearing day (004 consumed APIs, Draft body; FR-025).
 * Its text form carries ids and the version only: the lines' prompts are never logged.
 *
 * @param submitterId   the submitter, sent as {@code CJSCPPUID}
 * @param correlationId sent as {@code CPPCLIENTCORRELATIONID}
 * @param hearingId     the hearing
 * @param hearingDay    the hearing day (the batch's hearing date)
 * @param version       the version sent, L + 1
 * @param resultLines   the lines
 */
public record SaveCommand(UUID submitterId, String correlationId, UUID hearingId, LocalDate hearingDay, int version,
                          List<DraftLine> resultLines) {

    /**
     * Copies the list.
     *
     * @param submitterId   the submitter
     * @param correlationId the id
     * @param hearingId     the hearing
     * @param hearingDay    the day
     * @param version       the version
     * @param resultLines   the lines
     */
    public SaveCommand {
        resultLines = List.copyOf(resultLines);
    }

    @Override
    public String toString() {
        return "SaveCommand[hearingId=" + hearingId + ", hearingDay=" + hearingDay + ", version=" + version
                + ", lines=" + resultLines.size() + "]";
    }
}

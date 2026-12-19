package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Hearing's {@code share-days-results} for one hearing day (004 consumed APIs; FR-031). Its text
 * form carries ids and the version only: the clerk and the lines' prompts are never logged.
 *
 * @param submitterId   the submitter, sent as {@code CJSCPPUID}
 * @param correlationId sent as {@code CPPCLIENTCORRELATIONID}
 * @param hearingId     the hearing
 * @param hearingDay    the hearing day (the batch's hearing date)
 * @param version       the version sent, L + 1
 * @param courtClerk    the clerk profile
 * @param resultLines   the lines (FR-023)
 */
public record ShareCommand(UUID submitterId, String correlationId, UUID hearingId, LocalDate hearingDay, int version,
                           CourtClerk courtClerk, List<ShareResultLine> resultLines) {

    /**
     * Copies the list.
     *
     * @param submitterId   the submitter
     * @param correlationId the id
     * @param hearingId     the hearing
     * @param hearingDay    the day
     * @param version       the version
     * @param courtClerk    the clerk
     * @param resultLines   the lines
     */
    public ShareCommand {
        resultLines = List.copyOf(resultLines);
    }

    @Override
    public String toString() {
        return "ShareCommand[hearingId=" + hearingId + ", hearingDay=" + hearingDay + ", version=" + version
                + ", lines=" + resultLines.size() + "]";
    }
}

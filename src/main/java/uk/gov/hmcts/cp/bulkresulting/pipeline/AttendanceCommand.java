package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;

/**
 * Hearing's {@code update-defendant-attendance-on-hearing-day} for one defendant (004 consumed APIs).
 *
 * @param submitterId   the submitter, sent as {@code CJSCPPUID}
 * @param correlationId sent as {@code CPPCLIENTCORRELATIONID}
 * @param hearingId     the hearing
 * @param defendantId   the defendant
 * @param day           the hearing day (the batch's hearing date)
 * @param attendance    the batch's attendance
 */
public record AttendanceCommand(UUID submitterId, String correlationId, UUID hearingId, UUID defendantId,
                                LocalDate day, AttendanceType attendance) {
}

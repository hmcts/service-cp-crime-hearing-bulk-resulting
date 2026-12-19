package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;

/**
 * What the pipeline reads of a row's batch (003 FR-024).
 *
 * @param submitterId the submitter: every call is made as them (FR-015)
 * @param hearingDate the batch's hearing date
 * @param attendance  the batch's attendance, sent for every defendant
 * @param logRef      the {@code bulkId}, or the {@code batchRef} that replaces it in telemetry (003 FR-033a)
 * @param courtCentreId     the batch's court centre (the read step's WRONG_COURT check)
 * @param templateLineCount the stored template's line count (recognising this batch's lines, FR-024)
 */
public record BatchFacts(UUID submitterId, LocalDate hearingDate, AttendanceType attendance, UUID logRef,
                         UUID courtCentreId, int templateLineCount) {
}

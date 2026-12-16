package uk.gov.hmcts.cp.bulkresulting.submit;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * A batch submission (FR-001): one court centre, one hearing date, the hearings, one template and
 * one attendance type. The controller applies the attendance default before building it.
 *
 * @param bulkId         the client-generated batch id
 * @param courtCentreId  the court centre
 * @param hearingDate    the hearing date
 * @param hearingIds     the hearings, in the order sent
 * @param template       the template lines, in the order sent
 * @param attendanceType the attendance, {@link AttendanceType#NOT_PRESENT} when none was sent
 */
public record Submission(UUID bulkId, UUID courtCentreId, LocalDate hearingDate, List<UUID> hearingIds,
                         List<TemplateLine> template, AttendanceType attendanceType) {

    /**
     * Checks the fields and copies the lists.
     *
     * @param bulkId         the batch id
     * @param courtCentreId  the court centre
     * @param hearingDate    the hearing date
     * @param hearingIds     the hearings
     * @param template       the template
     * @param attendanceType the attendance
     */
    public Submission {
        Objects.requireNonNull(bulkId, "bulkId");
        Objects.requireNonNull(courtCentreId, "courtCentreId");
        Objects.requireNonNull(hearingDate, "hearingDate");
        Objects.requireNonNull(attendanceType, "attendanceType");
        hearingIds = List.copyOf(hearingIds);
        template = List.copyOf(template);
    }
}

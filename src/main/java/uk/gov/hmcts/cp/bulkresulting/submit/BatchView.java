package uk.gov.hmcts.cp.bulkresulting.submit;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A batch as recorded, for support (003 FR-026). The statuses, step, attendance and mode are the
 * stored values, unjudged: the web mapper fails explicitly on one the contract does not define. No
 * defendant data, court clerk name or prompt value is carried.
 *
 * @param bulkId                 the batch id
 * @param reference              the batch's telemetry reference: its {@code batch_ref} when the
 *                               {@code bulkId} is withheld from telemetry (FR-033a), otherwise the
 *                               {@code bulkId}
 * @param createdAt              when the batch was created
 * @param createdBy              the submitter's user id
 * @param courtCentreId          the court centre
 * @param hearingDate            the hearing date
 * @param status                 the stored batch status
 * @param attendanceType         the stored attendance, {@code NOT_PRESENT} when none is stored
 * @param templateValidationMode the stored template check mode
 * @param resultShortCodes       the template lines' short codes, in template order
 * @param takenCount             the hearings taken
 * @param notTakenCount          the hearings not taken
 * @param hearings               one row per requested hearing, by hearing id
 */
public record BatchView(UUID bulkId, String reference, Instant createdAt, UUID createdBy, UUID courtCentreId,
                        LocalDate hearingDate, String status, String attendanceType, String templateValidationMode,
                        List<String> resultShortCodes, int takenCount, int notTakenCount, List<Row> hearings) {

    /**
     * Copies the lists.
     */
    public BatchView {
        resultShortCodes = List.copyOf(resultShortCodes);
        hearings = List.copyOf(hearings);
    }

    /**
     * A requested hearing's row, as stored.
     *
     * @param hearingId     the hearing
     * @param status        the stored row status
     * @param caseIds       the hearing's cases, as hearing returned them at submit
     * @param takenByBulkId the batch holding the hearing in flight, for a NOT_TAKEN row; otherwise null
     * @param step          the step processing last reached, or null
     * @param failureCode   the failure code recorded, or null
     * @param updatedAt     when the row last changed
     */
    public record Row(UUID hearingId, String status, List<UUID> caseIds, UUID takenByBulkId, String step,
                      String failureCode, Instant updatedAt) {

        /**
         * Copies the case ids.
         */
        public Row {
            caseIds = List.copyOf(caseIds);
        }
    }
}

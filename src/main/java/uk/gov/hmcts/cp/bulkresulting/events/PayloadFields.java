package uk.gov.hmcts.cp.bulkresulting.events;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The payload fields 005 reads, as the envelope reader found them (005 data-model, Required payload
 * fields). A field absent is null; a field present but malformed sets {@code malformed}.
 *
 * @param malformed          a field read is present but not a UUID, ISO date, integer or non-empty string
 * @param hearingId          {@code hearingId}
 * @param defendantId        {@code defendantId}
 * @param hearingDay         {@code attendanceDay.day}, {@code info.hearingDay} or {@code hearingDay}
 * @param errorType          {@code error.type}
 * @param errorCode          {@code error.code}
 * @param lastUpdatedVersion {@code info.lastUpdatedVersion}
 * @param rulesEvaluated     {@code rulesEvaluated}, only when every entry is a bounded id
 */
public record PayloadFields(boolean malformed, UUID hearingId, UUID defendantId, LocalDate hearingDay,
                            String errorType, String errorCode, Integer lastUpdatedVersion,
                            List<String> rulesEvaluated) {

    /**
     * Copies the list.
     *
     * @param malformed          malformed
     * @param hearingId          hearing
     * @param defendantId        defendant
     * @param hearingDay         day
     * @param errorType          type
     * @param errorCode          code
     * @param lastUpdatedVersion version
     * @param rulesEvaluated     rules
     */
    @SuppressWarnings("PMD.NullAssignment")
    public PayloadFields {
        rulesEvaluated = rulesEvaluated == null ? null : List.copyOf(rulesEvaluated);
    }
}

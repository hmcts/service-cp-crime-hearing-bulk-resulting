package uk.gov.hmcts.cp.bulkresulting.events.port;

import java.time.LocalDate;
import java.util.UUID;

/**
 * The intake's one read (FR-005, FR-007): whether a correlation id names a batch the service holds
 * that was not refused at submit, a hearing row of that batch, and the batch's date.
 */
public interface IntakeLookup {

    /**
     * Whether an event for this batch, hearing and day is kept.
     *
     * @param bulkId     the batch
     * @param hearingId  the hearing
     * @param hearingDay the day the correlation id names
     * @return true when it is kept
     */
    boolean keeps(UUID bulkId, UUID hearingId, LocalDate hearingDay);
}

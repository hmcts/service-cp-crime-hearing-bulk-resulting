package uk.gov.hmcts.cp.bulkresulting.events;

import java.time.LocalDate;
import java.util.UUID;

/**
 * A kept event's claim for the STATE "207" read (005 data-model, {@code read_claim_token}): what the
 * read needs, and the token the recording transaction must still find on the event.
 *
 * @param token       the claim token
 * @param hearingId   the hearing
 * @param hearingDay  the batch's hearing date
 * @param submitterId the batch's submitter ({@code created_by}), as whom the read is made
 */
public record SharedReadClaim(UUID token, UUID hearingId, LocalDate hearingDay, UUID submitterId) {
}

package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.Set;
import java.util.UUID;

/**
 * The hearings listing lists for one bulk business type at a court on a date, read fresh at the
 * submit (FR-009).
 *
 * @param hearingIds every hearing id in listing's answer, with or without a hearing day
 * @param truncated  whether listing's answer was cut to its page size ({@code pageCount} above 1), so
 *                   a hearing missing from it may still be listed
 */
public record ListedHearings(Set<UUID> hearingIds, boolean truncated) {

    /**
     * Copies the ids.
     *
     * @param hearingIds the hearing ids
     * @param truncated  whether the answer was truncated
     */
    public ListedHearings {
        hearingIds = Set.copyOf(hearingIds);
    }
}

package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/** The draft-ownership record ({@code bulk_draft_owner}): which bulk batch wrote which draft version. */
public interface DraftOwners {

    /**
     * The draft version bulk last wrote for a hearing day.
     *
     * @param hearingId the hearing
     * @param day       the hearing day
     * @return the version, or empty when bulk has written none
     */
    Optional<Integer> versionWritten(UUID hearingId, LocalDate day);

    /**
     * Whether the record names this batch at the version given: the check of a resumed attempt's
     * first claim (004 FR-028; the ownership rule decided 19 Dec 2026, confirmed 22 Dec 2026). Read
     * {@code FOR SHARE} in the caller's transaction,
     * the last lock in the order, so it may wait for a writer of the record; it writes nothing.
     *
     * @param hearingId the hearing
     * @param day       the hearing day
     * @param bulkId    the batch
     * @param version   the version the record must name (the version read plus one)
     * @return true when the record names this batch at that version; false with no record, another
     *         batch's or another version
     */
    boolean namesBatchAt(UUID hearingId, LocalDate day, UUID bulkId, int version);
}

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
}

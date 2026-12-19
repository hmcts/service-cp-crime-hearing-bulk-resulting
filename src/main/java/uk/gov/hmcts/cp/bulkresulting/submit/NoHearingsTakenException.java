package uk.gov.hmcts.cp.bulkresulting.submit;

import java.io.Serial;
import java.util.List;
import java.util.UUID;

/** Every requested hearing is in flight in another batch: the batch is REFUSED (409, FR-022). */
public class NoHearingsTakenException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final List<UUID> hearingIds;

    /**
     * Creates the exception.
     *
     * @param hearingIds every requested hearing
     */
    public NoHearingsTakenException(final List<UUID> hearingIds) {
        super("Every hearing is already in flight in another batch");
        this.hearingIds = List.copyOf(hearingIds);
    }

    public List<UUID> getHearingIds() {
        return hearingIds;
    }
}

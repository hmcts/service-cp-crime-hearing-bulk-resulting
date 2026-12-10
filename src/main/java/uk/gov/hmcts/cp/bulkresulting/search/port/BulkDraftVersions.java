package uk.gov.hmcts.cp.bulkresulting.search.port;

import java.time.LocalDate;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * The draft versions bulk recorded as its own for hearings on a day: a draft whose version equals
 * the one recorded for its hearing is bulk's own. Read inside the batch snapshot.
 */
public interface BulkDraftVersions {

    /**
     * The version bulk wrote for each of the hearings on the day that it has a record for.
     *
     * @param hearingIds the hearings
     * @param day        the hearing day searched
     * @return the recorded version by hearing id; hearings with no record are absent
     */
    Map<UUID, Integer> versionsWritten(Collection<UUID> hearingIds, LocalDate day);
}

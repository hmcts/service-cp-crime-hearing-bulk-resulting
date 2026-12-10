package uk.gov.hmcts.cp.bulkresulting.search.port;

import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

/** The share state of the hearings in a courtroom on a day, read as the calling user. */
public interface ShareStates {

    /**
     * The share state of each hearing in a courtroom on a day.
     *
     * @param day           the hearing day
     * @param courtCentreId the court centre
     * @param courtRoomId   the courtroom
     * @param caller        the calling user
     * @return the state by hearing id; hearings not returned are absent
     */
    Map<UUID, HearingShareState> shareStates(LocalDate day, UUID courtCentreId, UUID courtRoomId,
                                             CallerContext caller);
}

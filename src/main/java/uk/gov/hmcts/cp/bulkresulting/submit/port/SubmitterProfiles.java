package uk.gov.hmcts.cp.bulkresulting.submit.port;

import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitterProfile;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitterProfileException;

/** The submitter's own profile, read from usersgroups as the submitter (FR-006). */
public interface SubmitterProfiles {

    /**
     * Reads the caller's profile.
     *
     * @param caller the submitter
     * @return the complete profile
     * @throws SubmitterProfileException when no complete profile is read
     */
    SubmitterProfile profile(CallerContext caller);
}

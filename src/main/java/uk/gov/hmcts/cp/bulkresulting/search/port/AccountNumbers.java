package uk.gov.hmcts.cp.bulkresulting.search.port;

import java.util.Optional;
import java.util.UUID;

/** The account number of a case, read as the calling user. */
public interface AccountNumbers {

    /**
     * The account number of a case.
     *
     * @param caseId the case
     * @param caller the calling user
     * @return the account number, if the case has one
     */
    Optional<String> accountNumber(UUID caseId, CallerContext caller);
}

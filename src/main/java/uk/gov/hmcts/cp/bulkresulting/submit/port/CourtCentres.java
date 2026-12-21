package uk.gov.hmcts.cp.bulkresulting.submit.port;

import java.util.Optional;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;

/** A court centre's organisation unit, read from reference data as the submitter (003 consumed read 2). */
public interface CourtCentres {

    /**
     * The OU code of a court centre, used only as listing's {@code ouCode}.
     *
     * @param courtCentreId the batch's court centre
     * @param caller        the submitter
     * @return the OU code, or empty when reference data has no such organisation unit or it has no OU code
     * @throws CpDependencyException when no usable answer arrives
     */
    Optional<String> ouCode(UUID courtCentreId, CallerContext caller);
}

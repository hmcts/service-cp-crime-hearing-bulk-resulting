package uk.gov.hmcts.cp.bulkresulting.submit.port;

import java.util.Optional;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.HearingFacts;

/** One hearing, read from hearing's {@code get.hearing} as the submitter. */
public interface Hearings {

    /**
     * Reads a hearing.
     *
     * @param hearingId the hearing
     * @param caller    the submitter
     * @return the facts, or empty when hearing does not return the hearing to the submitter
     * @throws CpDependencyException when no usable answer arrives
     */
    Optional<HearingFacts> hearing(UUID hearingId, CallerContext caller);
}

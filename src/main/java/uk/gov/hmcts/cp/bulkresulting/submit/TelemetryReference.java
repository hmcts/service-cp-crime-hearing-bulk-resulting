package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.Collection;
import java.util.UUID;

/**
 * Decides whether a {@code bulkId} may be written to telemetry (FR-033a). A {@code bulkId} equal to
 * the submitter's user id, or to a defendant or master defendant id in the hearings read, is
 * withheld: the batch gets a random reference instead, from which neither can be recovered, used
 * wherever its {@code bulkId} would be logged.
 */
public final class TelemetryReference {

    private TelemetryReference() {
    }

    /**
     * Decides the batch's telemetry reference.
     *
     * @param bulkId      the batch id
     * @param submitterId the submitter's user id
     * @param hearings    the hearings read
     * @return a new random reference when the {@code bulkId} must be withheld, otherwise null
     */
    public static UUID decide(final UUID bulkId, final UUID submitterId, final Collection<HearingFacts> hearings) {
        final boolean withheld = bulkId.equals(submitterId)
                || hearings.stream().anyMatch(hearing -> hearing.personIds().contains(bulkId));
        return withheld ? UUID.randomUUID() : null;
    }
}

package uk.gov.hmcts.cp.bulkresulting.submit;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

/**
 * The hearing checks of the submit (FR-008, constitution Principle VI), judged on what hearing
 * returned to the submitter, never on the request beyond its ids: every hearing returned, at the
 * batch's court centre and with a hearing day on the batch's hearing date.
 *
 * <p>The checks run in {@link Failure}'s order; the first that any hearing fails decides the code,
 * and the refusal names every hearing failing that check, in request order.</p>
 */
public final class CourtConsistencyCheck {

    /** The hearing checks, in the order they are judged. */
    public enum Failure {
        /** Hearing did not return the hearing to the submitter. */
        HEARING_NOT_FOUND,
        /** Hearing records the hearing at another court centre. */
        HEARING_NOT_AT_COURT,
        /** The hearing has no hearing day on the batch's hearing date. */
        HEARING_NOT_ON_DATE
    }

    /**
     * The check that refused the submit and every hearing failing it.
     *
     * @param failure    the first check any hearing failed
     * @param hearingIds every hearing failing it, in request order
     */
    public record Refusal(Failure failure, List<UUID> hearingIds) {

        /**
         * Copies the ids.
         *
         * @param failure    the check
         * @param hearingIds the hearings
         */
        public Refusal {
            hearingIds = List.copyOf(hearingIds);
        }
    }

    private CourtConsistencyCheck() {
    }

    /**
     * Judges the hearings read for a submit.
     *
     * @param courtCentreId the batch's court centre
     * @param hearingDate   the batch's hearing date
     * @param hearingIds    the requested hearings, in request order
     * @param read          what hearing returned for each, in the same order; empty when not returned
     * @return the refusal, or empty when every hearing passes every check
     */
    public static Optional<Refusal> judge(final UUID courtCentreId, final LocalDate hearingDate,
                                          final List<UUID> hearingIds, final List<Optional<HearingFacts>> read) {
        // Lazily, in check order: the first check with any failing hearing decides.
        return Arrays.stream(Failure.values())
                .map(failure -> new Refusal(failure, IntStream.range(0, hearingIds.size())
                        .filter(index -> fails(failure, read.get(index), courtCentreId, hearingDate))
                        .mapToObj(hearingIds::get)
                        .toList()))
                .filter(refusal -> !refusal.hearingIds().isEmpty())
                .findFirst();
    }

    // Each check is judged on its own; the order of Failure makes the earlier checks decide.
    private static boolean fails(final Failure failure, final Optional<HearingFacts> read, final UUID courtCentreId,
                                 final LocalDate hearingDate) {
        return switch (failure) {
            case HEARING_NOT_FOUND -> read.isEmpty();
            case HEARING_NOT_AT_COURT -> read.filter(facts -> !courtCentreId.equals(facts.courtCentreId())).isPresent();
            case HEARING_NOT_ON_DATE -> read.filter(facts -> !facts.sittingDates().contains(hearingDate)).isPresent();
        };
    }
}

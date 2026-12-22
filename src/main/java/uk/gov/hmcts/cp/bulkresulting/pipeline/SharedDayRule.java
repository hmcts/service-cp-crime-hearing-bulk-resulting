package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * The service's one shared-day rule (FR-020; row-contract.md, Shared-day rule), used by 004's read
 * step, 005 and 006. A line with a {@code sharedDate} is shared. The day is shared when every target
 * offence has a shared line, partly shared when some have, not shared when none have. A shared line
 * for an offence outside the targets counts for neither side. Deleted and disabled lines count, as
 * hearing's own all-targets-shared check counts them (the row contract's default). Pure.
 */
public final class SharedDayRule {

    private SharedDayRule() {
    }

    /** The rule's answer. */
    public sealed interface Answer permits Shared, PartlyShared, NotShared {
    }

    /**
     * Every target offence has a shared line.
     *
     * @param thisBatchs  whether one of those shared lines is this batch's
     * @param sharedBy    the first shared line's sharer, or null when absent (SHARED_ELSEWHERE)
     * @param sharedOn    the latest shared date
     * @param ownSharedBy the sharer of the first of this batch's shared lines, or null when there is none or
     *                    hearing gives none
     * @param ownSharedOn the latest shared date of this batch's lines, or null when there is none
     */
    public record Shared(boolean thisBatchs, UUID sharedBy, LocalDate sharedOn, UUID ownSharedBy,
                         LocalDate ownSharedOn) implements Answer {

        /**
         * Who shared a day with this batch's lines, as SUCCESS records it: the sharer of the first of this
         * batch's shared lines, null when hearing gives none.
         *
         * @return the sharer, or null
         */
        public UUID successSharedBy() {
            return ownSharedBy;
        }

        /**
         * The day a day with this batch's lines was shared, as SUCCESS records it: the latest shared date of
         * every shared target line, as for SHARED_ELSEWHERE.
         *
         * @return the shared date
         */
        public LocalDate successSharedOn() {
            return sharedOn;
        }
    }

    /** Some target offence has a shared line and some has none. */
    public record PartlyShared() implements Answer {
    }

    /** No target offence has a shared line. */
    public record NotShared() implements Answer {
    }

    /**
     * Judges a day.
     *
     * @param lines            hearing's share-result lines, in its order
     * @param targetOffenceIds the offences read
     * @param thisBatchsLine   whether a line is this batch's
     * @return the answer
     */
    public static Answer judge(final List<ShareLine> lines, final Set<UUID> targetOffenceIds,
                               final Predicate<ShareLine> thisBatchsLine) {
        final List<ShareLine> shared = lines.stream()
                .filter(line -> line.sharedDate() != null && targetOffenceIds.contains(line.offenceId()))
                .toList();
        final Set<UUID> covered = shared.stream().map(ShareLine::offenceId).collect(Collectors.toSet());
        final Answer answer;
        if (shared.isEmpty()) {
            answer = new NotShared();
        } else if (covered.containsAll(targetOffenceIds)) {
            final List<ShareLine> own = shared.stream().filter(thisBatchsLine).toList();
            answer = new Shared(!own.isEmpty(), shared.getFirst().sharerId(), latest(shared),
                    own.isEmpty() ? null : own.getFirst().sharerId(), own.isEmpty() ? null : latest(own));
        } else {
            answer = new PartlyShared();
        }
        return answer;
    }

    private static LocalDate latest(final List<ShareLine> lines) {
        return lines.stream().map(ShareLine::sharedDate).max(Comparator.naturalOrder()).orElseThrow();
    }
}

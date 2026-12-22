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
     * @param thisBatchs whether one of those shared lines is this batch's
     * @param sharedBy   the sharer of the first of this batch's shared lines when the day is this batch's,
     *                   otherwise of the first shared line; null when absent
     * @param sharedOn   the latest shared date
     */
    public record Shared(boolean thisBatchs, UUID sharedBy, LocalDate sharedOn) implements Answer {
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
            // The sharer: of the first of this batch's shared lines when there is one, else of the first shared line.
            final ShareLine first = shared.stream().filter(thisBatchsLine).findFirst().orElse(null);
            answer = new Shared(first != null, first == null ? shared.getFirst().sharerId() : first.sharerId(),
                    shared.stream().map(ShareLine::sharedDate).max(Comparator.naturalOrder()).orElseThrow());
        } else {
            answer = new PartlyShared();
        }
        return answer;
    }
}

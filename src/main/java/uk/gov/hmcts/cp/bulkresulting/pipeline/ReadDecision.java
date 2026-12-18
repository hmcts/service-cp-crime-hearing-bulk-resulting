package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.UUID;

/** What a read step decided, for the worker to record (row-contract.md). Nothing is written to hearing. */
public sealed interface ReadDecision permits ReadDecision.Recorded, ReadDecision.Settled,
        ReadDecision.SharedElsewhere, ReadDecision.BackOff {

    /**
     * READ recorded: due at once for the save (FR-022).
     *
     * @param versionRead the version read, L (0 for no draft)
     * @param targets     the ids read
     */
    record Recorded(int versionRead, ReadTargets targets) implements ReadDecision {
    }

    /**
     * A final status with its code.
     *
     * @param outcome the status and code
     * @param detail  the bounded detail (step, dependency, status or failure kind only); null for
     *                SUCCESS and DRAFT_IN_PROGRESS, which are not failures
     */
    record Settled(FinalOutcome outcome, String detail) implements ReadDecision {
    }

    /**
     * SHARED_ELSEWHERE (FR-020).
     *
     * @param sharedBy the first shared line's sharer, or null
     * @param sharedOn the latest shared date
     */
    record SharedElsewhere(UUID sharedBy, LocalDate sharedOn) implements ReadDecision {
    }

    /**
     * A read that may pass later: back off (FR-035).
     *
     * @param detail the bounded cause
     */
    record BackOff(String detail) implements ReadDecision {
    }
}

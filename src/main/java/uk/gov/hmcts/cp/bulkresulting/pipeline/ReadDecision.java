package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.UUID;

/** What a read step decided, for the worker to record (row-contract.md). Nothing is written to hearing. */
public sealed interface ReadDecision permits ReadDecision.Recorded, ReadDecision.Settled,
        ReadDecision.Succeeded, ReadDecision.SharedElsewhere, ReadDecision.BackOff, ReadDecision.PermissionWithdrawn {

    /**
     * READ recorded: due at once for the save (FR-022).
     *
     * @param versionRead the version read, L (0 for no draft)
     * @param targets     the ids read
     */
    record Recorded(int versionRead, ReadTargets targets) implements ReadDecision {
    }

    /**
     * A final status other than SUCCESS, with its code. SUCCESS is {@link Succeeded}, which carries only the
     * shared day; the batch's submitter is recorded as who shared it by {@code HearingRows.finishSuccess}'s
     * own update.
     *
     * @param outcome the status and code; never SUCCESS
     * @param detail  the bounded detail (step, dependency, status or failure kind only); null for
     *                DRAFT_IN_PROGRESS, which is not a failure
     */
    record Settled(FinalOutcome outcome, String detail) implements ReadDecision {

        /**
         * Refuses any outcome whose status is SUCCESS.
         *
         * @param outcome the status and code
         * @param detail  the bounded detail
         */
        public Settled {
            if (outcome != null && FinalOutcome.SUCCESS.status().equals(outcome.status())) {
                throw new IllegalArgumentException("A settled read is never SUCCESS: it is Succeeded");
            }
        }
    }

    /**
     * SUCCESS: the day is shared with one or more of this batch's lines (FR-020). It carries only the
     * date; the batch's submitter, recorded as who shared it, is read in {@code HearingRows.finishSuccess}'s
     * update.
     *
     * @param sharedOn the latest shared date of this batch's own lines
     */
    record Succeeded(LocalDate sharedOn) implements ReadDecision {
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
     * @param detail        the bounded cause
     * @param recheckPassed whether the access re-check has passed, in this run or before, so the
     *                      back-off records the pass (row-contract.md, "Back-off")
     */
    record BackOff(String detail, boolean recheckPassed) implements ReadDecision {
    }

    /**
     * The access re-check found the submitter's permission gone (FR-018b): the row, and every row of
     * the batch not yet past its re-check, become NOT_ELIGIBLE (PERMISSION_WITHDRAWN).
     *
     * @param detail the bounded detail
     */
    record PermissionWithdrawn(String detail) implements ReadDecision {
    }
}

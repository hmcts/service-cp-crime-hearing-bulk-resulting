package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * One acquisition of reconcile's lease, exactly as the acquiring statement returned it (006 plan.md,
 * Run, lock and fence; FR-005, FR-006, FR-010). Its times are the database clock's; nothing is read
 * back by name. The run also notes the monotonic time at acquisition, so that time left is measured
 * without the instance clock.
 *
 * @param lockedAt      when the lease was taken, on the database clock: the run's start
 * @param lockUntil     when it lapses ({@code lockedAt + lockAtMostFor})
 * @param lockedBy      {@code <host>/<runId>}
 * @param runMargin     the cutoff's distance before {@code lockUntil}
 * @param acquiredNanos the monotonic clock ({@code System.nanoTime()}) read just before the acquiring
 *                      statement, so the local cutoff errs early
 */
public record RunLease(Instant lockedAt, Instant lockUntil, String lockedBy, Duration runMargin, long acquiredNanos) {

    /** The lease row's name in {@code bulk_job_lock}, shared by the lock and the fence. */
    public static final String NAME = "bulk-reconcile";

    /**
     * The run's id: the part of {@code locked_by} after its host ({@code <host>/<runId>}).
     *
     * @return the run id the lock wrote
     */
    public UUID runId() {
        return UUID.fromString(lockedBy.substring(lockedBy.lastIndexOf('/') + 1));
    }

    /**
     * The run's cutoff on the database clock: no change of the run may start its commit after it.
     *
     * @return {@code lockUntil − runMargin}
     */
    public Instant cutoff() {
        return lockUntil.minus(runMargin);
    }

    /**
     * The cutoff on the monotonic clock: the acquisition's monotonic time plus the time from
     * {@code lockedAt} to the cutoff, so no instance clock is read.
     *
     * @return the monotonic time ({@code System.nanoTime()} scale) of the cutoff
     */
    public long cutoffNanos() {
        return acquiredNanos + Duration.between(lockedAt, cutoff()).toNanos();
    }
}

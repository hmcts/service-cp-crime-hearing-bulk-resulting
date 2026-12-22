package uk.gov.hmcts.cp.bulkresulting.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;
import uk.gov.hmcts.cp.bulkresulting.events.persistence.TransientLockRetry;

/**
 * {@code bulkresulting.events.*} (005 data-model, Configuration).
 *
 * @param enabled               starts the listener; with false no broker connection is attempted
 * @param sweepInterval         between sweeps, and how far a waiting event moves on
 * @param maxFailedApplications the failed applications that make an event ERROR
 * @param sweepBatchSize        events per sweep
 * @param applierParallelism    the applier's worker threads per instance, each applying one kept event
 *                              handed over by the intake (the sweep applies on its own thread besides)
 * @param applierQueueCapacity  kept events waiting for an applier worker; one handed over when it is full
 *                              is left to the sweep
 * @param redeliveryPauseCap    the longest pause before a message is thrown back
 * @param readClaim             how long a STATE "207" event is held for its shared-results read
 * @param lockTimeout           the longest lock wait in each of 005's transactions ({@code lock_timeout}), at
 *                              least one millisecond
 * @param idleInTransactionTimeout the longest idle time inside each of 005's transactions
 *                              ({@code idle_in_transaction_session_timeout}), at least one millisecond
 */
@Validated
@ConfigurationProperties("bulkresulting.events")
public record OutcomeEventsProperties(boolean enabled, @NotNull Duration sweepInterval,
                                      @Min(1) int maxFailedApplications, @Min(1) int sweepBatchSize,
                                      @Min(1) int applierParallelism, @Min(1) int applierQueueCapacity,
                                      @NotNull Duration redeliveryPauseCap, @NotNull Duration readClaim,
                                      @NotNull Duration lockTimeout, @NotNull Duration idleInTransactionTimeout) {

    /**
     * Refuses non-positive durations, naming the setting.
     *
     * @param sweepInterval         sweep
     * @param maxFailedApplications limit
     * @param sweepBatchSize        batch
     * @param applierParallelism    parallelism
     * @param applierQueueCapacity  queue
     * @param redeliveryPauseCap    cap
     * @param readClaim             claim
     * @param lockTimeout           lock timeout
     * @param idleInTransactionTimeout idle timeout
     * @param enabled               enabled
     */
    public OutcomeEventsProperties {
        if (sweepInterval != null && !sweepInterval.isPositive()) {
            throw new IllegalStateException("bulkresulting.events.sweep-interval must be positive");
        }
        if (redeliveryPauseCap != null && !redeliveryPauseCap.isPositive()) {
            throw new IllegalStateException("bulkresulting.events.redelivery-pause-cap must be positive");
        }
        if (lockTimeout != null && lockTimeout.toMillis() < 1) {
            // A sub-millisecond value would be set as 0ms, which PostgreSQL reads as no timeout.
            throw new IllegalStateException("bulkresulting.events.lock-timeout must be at least 1ms");
        }
        if (idleInTransactionTimeout != null && idleInTransactionTimeout.toMillis() < 1) {
            throw new IllegalStateException("bulkresulting.events.idle-in-transaction-timeout must be at least 1ms");
        }
    }

    /**
     * The bounds of each of 005's transactions.
     *
     * @return the lock and idle-in-transaction timeouts
     */
    public TransientLockRetry.Bounds transactionBounds() {
        return new TransientLockRetry.Bounds(lockTimeout, idleInTransactionTimeout);
    }
}

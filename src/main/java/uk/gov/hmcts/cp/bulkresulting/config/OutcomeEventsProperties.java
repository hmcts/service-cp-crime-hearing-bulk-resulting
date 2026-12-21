package uk.gov.hmcts.cp.bulkresulting.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * {@code bulkresulting.events.*} (005 data-model, Configuration).
 *
 * @param enabled               starts the listener; with false no broker connection is attempted
 * @param sweepInterval         between sweeps, and how far a waiting event moves on
 * @param maxFailedApplications the failed applications that make an event ERROR
 * @param sweepBatchSize        events per sweep
 * @param applierParallelism    not used in this slice (the sweep applies in turn)
 * @param redeliveryPauseCap    the longest pause before a message is thrown back
 * @param readClaim             how long a STATE "207" event is held for its shared-results read
 */
@Validated
@ConfigurationProperties("bulkresulting.events")
public record OutcomeEventsProperties(boolean enabled, @NotNull Duration sweepInterval,
                                      @Min(1) int maxFailedApplications, @Min(1) int sweepBatchSize,
                                      @Min(1) int applierParallelism, @NotNull Duration redeliveryPauseCap,
                                      @NotNull Duration readClaim) {

    /**
     * Refuses non-positive durations, naming the setting.
     *
     * @param sweepInterval         sweep
     * @param maxFailedApplications limit
     * @param sweepBatchSize        batch
     * @param applierParallelism    parallelism
     * @param redeliveryPauseCap    cap
     * @param readClaim             claim
     * @param enabled               enabled
     */
    public OutcomeEventsProperties {
        if (sweepInterval != null && !sweepInterval.isPositive()) {
            throw new IllegalStateException("bulkresulting.events.sweep-interval must be positive");
        }
        if (redeliveryPauseCap != null && !redeliveryPauseCap.isPositive()) {
            throw new IllegalStateException("bulkresulting.events.redelivery-pause-cap must be positive");
        }
    }
}

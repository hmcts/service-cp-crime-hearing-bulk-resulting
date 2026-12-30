package uk.gov.hmcts.cp.bulkresulting.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Reconcile's settings, {@code bulkresulting.reconcile.*} (006 plan.md, Settings; FR-026). Its own
 * record, as 004's {@link PipelineProperties} and 005's {@link OutcomeEventsProperties} are. The settle
 * delay is 004's {@code bulkresulting.pipeline.event-wait}. None is published by {@code GET /config}.
 *
 * @param interval              between runs
 * @param giveUpBudget          from a row's first UNCONFIRMED to its give-up
 * @param lockAtMostFor         a run's lease
 * @param lockAtLeastFor        the least a lease is held, counted from when it was taken
 * @param runMargin             the cutoff's distance before the lease ends
 * @param connectTimeout        a read's connect timeout
 * @param readTimeout           a read's read timeout
 * @param readsInFlight         reads at once
 * @param giveUpChecksPerRun    the least give-up checks reserved in a run
 * @param giveUpChecksMaxPerRun the most give-up checks reserved in a run
 * @param verificationPeriod    how long an unverified give-up is checked
 */
@Validated
@ConfigurationProperties("bulkresulting.reconcile")
public record ReconcileProperties(@NotNull Duration interval, @NotNull Duration giveUpBudget,
                                  @NotNull Duration lockAtMostFor, @NotNull Duration lockAtLeastFor,
                                  @NotNull Duration runMargin, @NotNull Duration connectTimeout,
                                  @NotNull Duration readTimeout, @Min(1) int readsInFlight,
                                  @Min(1) int giveUpChecksPerRun, @Min(1) int giveUpChecksMaxPerRun,
                                  @NotNull Duration verificationPeriod) {
}

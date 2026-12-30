package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Duration;

/**
 * Reconcile's settings as the core reads them (006 plan.md, Settings; FR-026): 006's own, and 004's
 * event wait, which is reconcile's settle delay.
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
 * @param eventWait             004's event wait: the settle delay
 */
public record ReconcileSettings(Duration interval, Duration giveUpBudget, Duration lockAtMostFor,
                                Duration lockAtLeastFor, Duration runMargin, Duration connectTimeout,
                                Duration readTimeout, int readsInFlight, int giveUpChecksPerRun,
                                int giveUpChecksMaxPerRun, Duration verificationPeriod, Duration eventWait) {
}

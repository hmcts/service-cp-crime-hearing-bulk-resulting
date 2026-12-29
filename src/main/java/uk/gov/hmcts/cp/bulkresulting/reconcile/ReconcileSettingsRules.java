package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The consistency rules of reconcile's settings (006 plan.md, Settings; FR-026, US6 scenario 6). Each
 * violation names the setting it is about: {@code bulkresulting.reconcile.<name>}, or 004's
 * {@code bulkresulting.pipeline.event-wait}.
 */
public final class ReconcileSettingsRules {

    private static final String PREFIX = "bulkresulting.reconcile.";
    private static final String EVENT_WAIT = "bulkresulting.pipeline.event-wait";
    private static final String LOCK_AT_MOST_FOR = "lock-at-most-for";
    private static final String LOCK_AT_LEAST_FOR = "lock-at-least-for";
    /** The worst-case run's start (plan.md, One run: "10 s to start"). */
    private static final Duration START = Duration.ofSeconds(10);
    /** The worst-case run's slot changes (plan.md, One run: "20 s of slot changes"). */
    private static final Duration SLOT_CHANGES = Duration.ofSeconds(20);
    /** The change after each read in a round. */
    private static final Duration CHANGE = Duration.ofSeconds(1);
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    /** The overdue UNCONFIRMED rows of the threshold workload (SC-002), one read each. */
    private static final int OVERDUE_ROWS = 100;

    private ReconcileSettingsRules() {
    }

    /**
     * The rules the settings break, in the order they are checked; the read rule is checked last, after
     * the worst-case run's rule that implies it. The comparisons are made only once
     * every duration is positive and every count at least 1. A sum longer than the longest
     * {@link Duration} breaks the rule it is compared in, naming that rule's setting.
     *
     * @param settings the settings
     * @return one message per rule broken, each naming its setting; empty when every rule holds
     */
    public static List<String> violations(final ReconcileSettings settings) {
        final List<String> violations = new ArrayList<>(positive(settings));
        if (violations.isEmpty()) {
            check(violations, settings.lockAtLeastFor().compareTo(settings.lockAtMostFor()) < 0,
                    PREFIX + LOCK_AT_LEAST_FOR + " must be less than lock-at-most-for");
            check(violations, settings.lockAtMostFor().compareTo(settings.interval()) < 0,
                    PREFIX + LOCK_AT_MOST_FOR + " must be less than interval");
            check(violations, settings.giveUpBudget().compareTo(settings.eventWait()) > 0,
                    PREFIX + "give-up-budget must exceed " + EVENT_WAIT);
            check(violations, plus(settings.interval(), settings.lockAtMostFor())
                            .filter(least -> settings.verificationPeriod().compareTo(least) >= 0).isPresent(),
                    PREFIX + "verification-period must be at least interval + lock-at-most-for");
            check(violations, settings.giveUpChecksPerRun() <= settings.giveUpChecksMaxPerRun(),
                    PREFIX + "give-up-checks-per-run must not exceed give-up-checks-max-per-run");
            check(violations, worstCaseRun(settings).filter(run -> run.compareTo(settings.lockAtMostFor()
                            .minus(settings.runMargin())) <= 0).isPresent(),
                    PREFIX + LOCK_AT_MOST_FOR + " must be at least run-margin + the worst-case run (start + slot"
                            + " changes + one read round per reads-in-flight of the most give-up checks and 100 overdue"
                            + " rows, each round connect-timeout + read-timeout + 1 s)");
            // Last: the worst-case rule above implies it, so it is never the only one broken, and the first
            // violation, the one start-up reports, names the lease that, once met, is not refused again.
            check(violations, plus(settings.connectTimeout(), settings.readTimeout())
                            .flatMap(read -> plus(read, settings.runMargin()))
                            .filter(read -> read.compareTo(settings.lockAtMostFor()) < 0).isPresent(),
                    PREFIX + LOCK_AT_MOST_FOR + " must exceed connect-timeout + read-timeout + run-margin");
        }
        return List.copyOf(violations);
    }

    /**
     * The worst-case run at the most give-up checks (plan.md, Settings and Reserved checks): one read for
     * each reserved check and each overdue row, {@code reads-in-flight} at once, every read taking its
     * connect and its read timeout and followed by its change. Counted in {@code long}; empty when the run
     * is longer than the longest {@link Duration}, which no lease can hold.
     */
    private static Optional<Duration> worstCaseRun(final ReconcileSettings settings) {
        final long reads = (long) settings.giveUpChecksMaxPerRun() + OVERDUE_ROWS;
        final long rounds = (reads + settings.readsInFlight() - 1) / settings.readsInFlight();
        final Duration fixed = START.plus(SLOT_CHANGES);
        return plus(settings.connectTimeout(), settings.readTimeout()).flatMap(read -> plus(read, CHANGE))
                .filter(round -> round.getSeconds() < (Long.MAX_VALUE - fixed.getSeconds() - 1) / rounds)
                .map(round -> fixed.plus(round.multipliedBy(rounds)));
    }

    /**
     * The sum of two positive durations, or empty when it is longer than the longest {@link Duration},
     * checked without an exception.
     */
    private static Optional<Duration> plus(final Duration first, final Duration second) {
        final long carry = (first.getNano() + (long) second.getNano()) / NANOS_PER_SECOND;
        final boolean fits = first.getSeconds() <= Long.MAX_VALUE - second.getSeconds() - carry;
        return fits ? Optional.of(first.plus(second)) : Optional.empty();
    }

    private static List<String> positive(final ReconcileSettings settings) {
        final Map<String, Duration> durations = new LinkedHashMap<>();
        durations.put(PREFIX + "interval", settings.interval());
        durations.put(PREFIX + "give-up-budget", settings.giveUpBudget());
        durations.put(PREFIX + LOCK_AT_MOST_FOR, settings.lockAtMostFor());
        durations.put(PREFIX + LOCK_AT_LEAST_FOR, settings.lockAtLeastFor());
        durations.put(PREFIX + "run-margin", settings.runMargin());
        durations.put(PREFIX + "connect-timeout", settings.connectTimeout());
        durations.put(PREFIX + "read-timeout", settings.readTimeout());
        durations.put(PREFIX + "verification-period", settings.verificationPeriod());
        durations.put(EVENT_WAIT, settings.eventWait());
        final Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put(PREFIX + "reads-in-flight", settings.readsInFlight());
        counts.put(PREFIX + "give-up-checks-per-run", settings.giveUpChecksPerRun());
        counts.put(PREFIX + "give-up-checks-max-per-run", settings.giveUpChecksMaxPerRun());
        final List<String> violations = new ArrayList<>();
        durations.forEach((setting, duration) -> check(violations, duration.isPositive(), setting + " must be positive"));
        counts.forEach((setting, count) -> check(violations, count >= 1, setting + " must be at least 1"));
        return violations;
    }

    private static void check(final List<String> violations, final boolean holds, final String violation) {
        if (!holds) {
            violations.add(violation);
        }
    }
}

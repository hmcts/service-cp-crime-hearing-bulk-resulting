package uk.gov.hmcts.cp.bulkresulting.reconcile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.time.Duration;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The consistency rules of reconcile's settings (006 plan.md, Settings; FR-026; US6 scenario 6). */
@DisplayName("Reconcile's settings rules (FR-026)")
class ReconcileSettingsRulesTest {

    private static final String PREFIX = "bulkresulting.reconcile.";
    private static final String EVENT_WAIT = "bulkresulting.pipeline.event-wait";

    /**
     * The starting values: dev team decision, 23 Dec 2026 (interval 5 min, read timeout 10 s, 10 reads in flight, 10
     * give-up checks per run, verification period 24 h, event wait 60 s), and plan.md's other defaults, the lease
     * 4 min 15 s (dev team decision, 24 Dec 2026).
     */
    private static final ReconcileSettings DEFAULTS = new ReconcileSettings(Duration.ofMinutes(5),
            Duration.ofMinutes(30), Duration.ofSeconds(255), Duration.ofSeconds(30), Duration.ofSeconds(30),
            Duration.ofSeconds(2), Duration.ofSeconds(10), 10, 10, 50, Duration.ofHours(24), Duration.ofSeconds(60));

    /** One value of the defaults changed, by its setting's name. */
    private static ReconcileSettings with(final String setting, final Object value) {
        final Settings settings = new Settings(DEFAULTS);
        settings.set(setting, value);
        return settings.build();
    }

    private static ReconcileSettings changed(final UnaryOperator<Settings> change) {
        return change.apply(new Settings(DEFAULTS)).build();
    }

    private static List<String> violations(final ReconcileSettings settings) {
        return ReconcileSettingsRules.violations(settings);
    }

    @Test
    void the_starting_values_should_break_no_rule() {
        assertThat(violations(DEFAULTS)).isEmpty();
    }

    @Nested
    @DisplayName("Every duration positive, every count at least 1")
    class Positive {

        @ParameterizedTest
        @ValueSource(strings = {"interval", "give-up-budget", "lock-at-most-for", "lock-at-least-for", "run-margin",
            "connect-timeout", "read-timeout", "verification-period"})
        void a_zero_duration_should_be_refused_naming_it(final String setting) {
            assertThat(violations(with(setting, Duration.ZERO))).as("expected a violation naming " + setting)
                    .contains(PREFIX + setting + " must be positive");
        }

        @ParameterizedTest
        @ValueSource(strings = {"interval", "give-up-budget", "read-timeout", "verification-period"})
        void a_negative_duration_should_be_refused_naming_it(final String setting) {
            assertThat(violations(with(setting, Duration.ofSeconds(-1)))).as("expected a violation naming " + setting)
                    .contains(PREFIX + setting + " must be positive");
        }

        @ParameterizedTest
        @ValueSource(strings = {"reads-in-flight", "give-up-checks-per-run", "give-up-checks-max-per-run"})
        void a_zero_count_should_be_refused_naming_it(final String setting) {
            assertThat(violations(with(setting, 0))).as("expected a violation naming " + setting)
                    .contains(PREFIX + setting + " must be at least 1");
        }

        @Test
        void a_zero_event_wait_should_be_refused_naming_004s_setting() {
            assertThat(violations(with("event-wait", Duration.ZERO))).as("expected a violation naming " + EVENT_WAIT)
                    .contains(EVENT_WAIT + " must be positive");
        }
    }

    @Nested
    @DisplayName("Lease, interval and read timings")
    class Timings {

        @Test
        void lock_at_least_for_not_below_lock_at_most_for_should_be_refused() {
            assertThat(violations(with("lock-at-least-for", Duration.ofSeconds(255))))
                    .as("expected a violation naming lock-at-least-for")
                    .containsExactly(PREFIX + "lock-at-least-for must be less than lock-at-most-for");
        }

        @Test
        void lock_at_most_for_not_below_the_interval_should_be_refused() {
            assertThat(violations(with("interval", Duration.ofSeconds(255)))).as("expected a violation naming lock-at-most-for")
                    .containsExactly(PREFIX + "lock-at-most-for must be less than interval");
        }

        @Test
        void a_read_and_the_margin_not_fitting_in_the_lease_should_be_refused() {
            // 2 s + 10 s + 18 s = 30 s: the lease must be longer than one read and the margin.
            final ReconcileSettings settings = changed(change -> change.set("lock-at-most-for", Duration.ofSeconds(30))
                    .set("lock-at-least-for", Duration.ofSeconds(5)).set("run-margin", Duration.ofSeconds(18)));
            assertThat(violations(settings)).as("expected a violation naming lock-at-most-for")
                    .contains(PREFIX + "lock-at-most-for must exceed connect-timeout + read-timeout + run-margin");
        }

        @Test
        void a_give_up_budget_not_above_the_event_wait_should_be_refused() {
            assertThat(violations(with("give-up-budget", Duration.ofSeconds(60))))
                    .as("expected a violation naming give-up-budget")
                    .containsExactly(PREFIX + "give-up-budget must exceed " + EVENT_WAIT);
        }

        @Test
        void an_event_wait_as_long_as_the_budget_should_be_refused_naming_the_budget() {
            assertThat(violations(with("event-wait", Duration.ofMinutes(30))))
                    .as("expected a violation naming give-up-budget")
                    .containsExactly(PREFIX + "give-up-budget must exceed " + EVENT_WAIT);
        }
    }

    @Nested
    @DisplayName("Give-up checks")
    class Checks {

        @Test
        void a_verification_period_of_the_interval_alone_should_be_refused() {
            assertThat(violations(with("verification-period", Duration.ofMinutes(5))))
                    .as("expected a violation naming verification-period")
                    .containsExactly(PREFIX + "verification-period must be at least interval + lock-at-most-for");
        }

        @Test
        void a_verification_period_of_the_interval_and_the_lease_should_pass() {
            // 5 min + 4 min 15 s = 555 s.
            assertThat(violations(with("verification-period", Duration.ofSeconds(555)))).isEmpty();
        }

        @Test
        void a_verification_period_a_second_short_of_the_interval_and_the_lease_should_be_refused() {
            assertThat(violations(with("verification-period", Duration.ofSeconds(554))))
                    .as("expected a violation naming verification-period")
                    .containsExactly(PREFIX + "verification-period must be at least interval + lock-at-most-for");
        }

        @Test
        void an_interval_near_the_longest_duration_should_be_refused_naming_the_verification_period() {
            // interval + lock-at-most-for passes the longest Duration: no period is that long.
            final ReconcileSettings settings = with("interval", Duration.ofSeconds(Long.MAX_VALUE));
            assertThatCode(() -> violations(settings)).as("no unnamed exception").doesNotThrowAnyException();
            assertThat(violations(settings)).as("expected a violation naming verification-period")
                    .containsExactly(PREFIX + "verification-period must be at least interval + lock-at-most-for");
        }

        @Test
        void more_checks_per_run_than_the_most_should_be_refused() {
            assertThat(violations(with("give-up-checks-per-run", 51)))
                    .as("expected a violation naming give-up-checks-per-run")
                    .containsExactly(PREFIX + "give-up-checks-per-run must not exceed give-up-checks-max-per-run");
        }

        @Test
        void checks_per_run_equal_to_the_most_should_pass() {
            assertThat(violations(with("give-up-checks-per-run", 50))).isEmpty();
        }
    }

    @Nested
    @DisplayName("The worst-case run at the most checks fits before the cutoff")
    class WorstCase {

        private static final String WORST_CASE = PREFIX + "lock-at-most-for must be at least run-margin + the "
                + "worst-case run (start + slot changes + one read round per reads-in-flight of the most give-up checks "
                + "and 100 overdue rows, each round connect-timeout + read-timeout + 1 s)";

        /** The defaults' rounds: ceil((50 most checks + 100 overdue rows) / 10 reads in flight). */
        private static final long ROUNDS = 15;
        /** The first round, in seconds, refused before multiplying: (Long.MAX_VALUE - 30 s - 1 s) / rounds. */
        private static final long OVERFLOW_BOUND = (Long.MAX_VALUE - 31) / ROUNDS;
        private static final String UNDER_INTERVAL = PREFIX + "lock-at-most-for must be less than interval";
        private static final String VERIFICATION = PREFIX
                + "verification-period must be at least interval + lock-at-most-for";

        /**
         * The longest lease and interval, a 1 s margin, and a round of {@code OVERFLOW_BOUND + offset} seconds
         * (2 s connect + read + 1 s change).
         */
        private static ReconcileSettings atTheOverflowBound(final long offset) {
            return changed(change -> change.set("interval", Duration.ofSeconds(Long.MAX_VALUE))
                    .set("lock-at-most-for", Duration.ofSeconds(Long.MAX_VALUE))
                    .set("run-margin", Duration.ofSeconds(1))
                    .set("read-timeout", Duration.ofSeconds(OVERFLOW_BOUND + offset - 3)));
        }

        @Test
        void the_old_four_minute_lease_should_be_refused_naming_lock_at_most_for() {
            // A round can take its connect and its read time: 225 s of worst case against 4 min - 30 s = 210 s.
            assertThat(violations(with("lock-at-most-for", Duration.ofMinutes(4))))
                    .as("expected a violation naming lock-at-most-for").containsExactly(WORST_CASE);
        }

        @Test
        void the_most_checks_per_run_raised_past_the_window_should_be_refused() {
            // ceil(200 / 10) = 20 rounds x 13 s + 30 s = 290 s, past 225 s.
            assertThat(violations(with("give-up-checks-max-per-run", 100))).as("expected a violation naming "
                    + "lock-at-most-for").containsExactly(WORST_CASE);
        }

        @Test
        void fewer_reads_in_flight_past_the_window_should_be_refused() {
            // ceil(150 / 9) = 17 rounds x 13 s + 30 s = 251 s, past 225 s.
            assertThat(violations(with("reads-in-flight", 9))).as("expected a violation naming lock-at-most-for")
                    .containsExactly(WORST_CASE);
        }

        @Test
        void a_window_exactly_as_long_as_the_worst_case_should_pass() {
            // 225 s of worst case: a lease of 255 s with a 30 s margin leaves exactly 225 s.
            assertThat(violations(with("lock-at-most-for", Duration.ofSeconds(255)))).isEmpty();
        }

        @Test
        void a_window_a_second_short_of_the_worst_case_should_be_refused() {
            assertThat(violations(with("lock-at-most-for", Duration.ofSeconds(254))))
                    .as("expected a violation naming lock-at-most-for").containsExactly(WORST_CASE);
        }

        @Test
        void the_quickstarts_short_timings_should_break_no_rule() {
            // quickstart.md: 10 s + 20 s + ceil(110 / 10) = 11 rounds x (2 s + 3 s + 1 s) = 96 s, inside
            // 110 s - 5 s = 105 s.
            final ReconcileSettings quickstart = changed(change -> change.set("interval", Duration.ofMinutes(2))
                    .set("lock-at-most-for", Duration.ofSeconds(110)).set("lock-at-least-for", Duration.ofSeconds(5))
                    .set("run-margin", Duration.ofSeconds(5)).set("read-timeout", Duration.ofSeconds(3))
                    .set("give-up-checks-max-per-run", 10));
            assertThat(violations(quickstart)).isEmpty();
        }

        @Test
        void the_quickstarts_short_timings_at_the_default_most_checks_should_be_refused() {
            // At 50 checks: ceil(150 / 10) = 15 rounds x 6 s + 30 s = 120 s, past 105 s.
            final ReconcileSettings quickstart = changed(change -> change.set("interval", Duration.ofMinutes(2))
                    .set("lock-at-most-for", Duration.ofSeconds(110)).set("lock-at-least-for", Duration.ofSeconds(5))
                    .set("run-margin", Duration.ofSeconds(5)).set("read-timeout", Duration.ofSeconds(3)));
            assertThat(violations(quickstart)).as("expected a violation naming lock-at-most-for")
                    .containsExactly(WORST_CASE);
        }

        @Test
        void a_longer_read_timeout_past_the_window_should_be_refused() {
            // 15 rounds x (2 s + 10 s + 1 s) + 30 s = 225 s fits; 15 x 14 s + 30 s = 240 s does not.
            assertThat(violations(with("read-timeout", Duration.ofSeconds(10)))).isEmpty();
            assertThat(violations(with("read-timeout", Duration.ofSeconds(11)))).as("expected a violation naming "
                    + "lock-at-most-for").containsExactly(WORST_CASE);
        }

        @Test
        void a_longer_connect_timeout_past_the_window_should_be_refused() {
            // 15 rounds x (3 s + 10 s + 1 s) + 30 s = 240 s, past 225 s: a round costs its connect time too.
            assertThat(violations(with("connect-timeout", Duration.ofSeconds(3)))).as("expected a violation naming "
                    + "lock-at-most-for").containsExactly(WORST_CASE);
        }

        @Test
        void the_most_checks_per_run_at_the_largest_int_should_be_refused_naming_lock_at_most_for() {
            // 2147483647 + 100 reads counted without wrapping: far past any window.
            final ReconcileSettings settings = with("give-up-checks-max-per-run", Integer.MAX_VALUE);
            assertThatCode(() -> violations(settings)).as("no unnamed exception").doesNotThrowAnyException();
            assertThat(violations(settings)).as("expected a violation naming lock-at-most-for")
                    .containsExactly(WORST_CASE);
        }

        @Test
        void a_lease_too_short_for_one_read_should_report_the_worst_case_rule_first() {
            // A lease that holds the worst-case run and the margin always holds one read and the margin, so the
            // read rule is never the only one broken: start-up reports only the first, which must be the figure
            // that, once met, is not refused again.
            final ReconcileSettings settings = changed(change -> change.set("lock-at-most-for", Duration.ofSeconds(30))
                    .set("lock-at-least-for", Duration.ofSeconds(5)).set("run-margin", Duration.ofSeconds(18)));
            assertThat(violations(settings)).as("the worst-case rule reported before the read rule").containsExactly(
                    WORST_CASE, PREFIX + "lock-at-most-for must exceed connect-timeout + read-timeout + run-margin");
        }

        @Test
        void a_read_timeout_near_the_longest_duration_should_be_refused_naming_lock_at_most_for() {
            // connect-timeout + read-timeout passes the longest Duration: no lease is that long.
            final ReconcileSettings settings = with("read-timeout", Duration.ofSeconds(Long.MAX_VALUE));
            assertThatCode(() -> violations(settings)).as("no unnamed exception").doesNotThrowAnyException();
            assertThat(violations(settings)).as("expected violations naming lock-at-most-for").containsExactly(
                    WORST_CASE, PREFIX + "lock-at-most-for must exceed connect-timeout + read-timeout + run-margin");
        }

        @Test
        void every_read_at_once_with_the_most_checks_at_the_largest_int_should_count_two_rounds_and_pass() {
            // Two rounds (2147483747 reads, 2147483647 in flight): the round count's sum (reads + reads-in-flight
            // - 1) passes the largest int, so it is counted in long.
            final ReconcileSettings settings = changed(change -> change.set("reads-in-flight", Integer.MAX_VALUE)
                    .set("give-up-checks-max-per-run", Integer.MAX_VALUE));
            assertThatCode(() -> violations(settings)).as("no unnamed exception").doesNotThrowAnyException();
            assertThat(violations(settings)).as("two rounds of 13 s and 30 s fit").isEmpty();
        }

        @Test
        void a_round_that_fits_but_overflows_once_multiplied_should_be_refused_naming_lock_at_most_for() {
            // 2 s + Long.MAX_VALUE / 10 s + 1 s fits in a Duration; 15 rounds of it do not.
            final ReconcileSettings settings = with("read-timeout", Duration.ofSeconds(Long.MAX_VALUE / 10));
            assertThatCode(() -> violations(settings)).as("no unnamed exception").doesNotThrowAnyException();
            assertThat(violations(settings)).as("expected violations naming lock-at-most-for").containsExactly(
                    WORST_CASE, PREFIX + "lock-at-most-for must exceed connect-timeout + read-timeout + run-margin");
        }

        @Test
        void a_round_one_second_under_the_overflow_bound_should_be_costed() {
            // The longest lease, so the worst case alone decides: 30 s + 15 x (bound - 1) s fits before
            // Long.MAX_VALUE - 1 s. The lease and interval break their own rules, named apart.
            assertThat(violations(atTheOverflowBound(-1))).as("the round costed, the worst case fits")
                    .containsExactly(UNDER_INTERVAL, VERIFICATION);
        }

        @Test
        void a_round_at_the_overflow_bound_should_be_refused_naming_lock_at_most_for() {
            final ReconcileSettings settings = atTheOverflowBound(0);
            assertThatCode(() -> violations(settings)).as("no unnamed exception").doesNotThrowAnyException();
            assertThat(violations(settings)).as("the round count times the round cost refused before multiplying")
                    .containsExactly(UNDER_INTERVAL, VERIFICATION, WORST_CASE);
        }
    }

    /** A mutable copy of the settings, one value at a time by its setting's name. */
    private static final class Settings {

        private Duration interval;
        private Duration giveUpBudget;
        private Duration lockAtMostFor;
        private Duration lockAtLeastFor;
        private Duration runMargin;
        private Duration connectTimeout;
        private Duration readTimeout;
        private int readsInFlight;
        private int giveUpChecksPerRun;
        private int giveUpChecksMaxPerRun;
        private Duration verificationPeriod;
        private Duration eventWait;

        Settings(final ReconcileSettings from) {
            interval = from.interval();
            giveUpBudget = from.giveUpBudget();
            lockAtMostFor = from.lockAtMostFor();
            lockAtLeastFor = from.lockAtLeastFor();
            runMargin = from.runMargin();
            connectTimeout = from.connectTimeout();
            readTimeout = from.readTimeout();
            readsInFlight = from.readsInFlight();
            giveUpChecksPerRun = from.giveUpChecksPerRun();
            giveUpChecksMaxPerRun = from.giveUpChecksMaxPerRun();
            verificationPeriod = from.verificationPeriod();
            eventWait = from.eventWait();
        }

        Settings set(final String setting, final Object value) {
            switch (setting) {
                case "interval" -> interval = (Duration) value;
                case "give-up-budget" -> giveUpBudget = (Duration) value;
                case "lock-at-most-for" -> lockAtMostFor = (Duration) value;
                case "lock-at-least-for" -> lockAtLeastFor = (Duration) value;
                case "run-margin" -> runMargin = (Duration) value;
                case "connect-timeout" -> connectTimeout = (Duration) value;
                case "read-timeout" -> readTimeout = (Duration) value;
                case "reads-in-flight" -> readsInFlight = (Integer) value;
                case "give-up-checks-per-run" -> giveUpChecksPerRun = (Integer) value;
                case "give-up-checks-max-per-run" -> giveUpChecksMaxPerRun = (Integer) value;
                case "verification-period" -> verificationPeriod = (Duration) value;
                case "event-wait" -> eventWait = (Duration) value;
                default -> throw new IllegalArgumentException("No such setting: " + setting);
            }
            return this;
        }

        ReconcileSettings build() {
            return new ReconcileSettings(interval, giveUpBudget, lockAtMostFor, lockAtLeastFor, runMargin,
                    connectTimeout, readTimeout, readsInFlight, giveUpChecksPerRun, giveUpChecksMaxPerRun,
                    verificationPeriod, eventWait);
        }
    }
}

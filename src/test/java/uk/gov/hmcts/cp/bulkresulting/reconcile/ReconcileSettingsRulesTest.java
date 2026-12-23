package uk.gov.hmcts.cp.bulkresulting.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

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

    /** The starting values: user decision, 23 Dec 2026, and plan.md's other defaults. */
    private static final ReconcileSettings DEFAULTS = new ReconcileSettings(Duration.ofMinutes(5),
            Duration.ofMinutes(30), Duration.ofMinutes(4), Duration.ofSeconds(30), Duration.ofSeconds(30),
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
            assertThat(violations(with("lock-at-least-for", Duration.ofMinutes(4))))
                    .as("expected a violation naming lock-at-least-for")
                    .containsExactly(PREFIX + "lock-at-least-for must be less than lock-at-most-for");
        }

        @Test
        void lock_at_most_for_not_below_the_interval_should_be_refused() {
            assertThat(violations(with("interval", Duration.ofMinutes(4)))).as("expected a violation naming lock-at-most-for")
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
            assertThat(violations(with("verification-period", Duration.ofMinutes(9)))).isEmpty();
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

        private static final String WORST_CASE = PREFIX + "lock-at-most-for must exceed run-margin + the worst-case "
                + "run (start + slot changes + one read round per reads-in-flight of the most give-up checks and 100 "
                + "overdue rows, each round read-timeout + 1 s)";

        @Test
        void the_starting_values_should_fit_with_195_seconds_in_a_210_second_window() {
            // 10 s + 20 s + ceil(150 / 10) = 15 rounds x 11 s = 195 s, inside 4 min - 30 s = 210 s.
            assertThat(violations(DEFAULTS)).doesNotContain(WORST_CASE);
        }

        @Test
        void the_most_checks_per_run_raised_past_the_window_should_be_refused() {
            // ceil(200 / 10) = 20 rounds x 11 s + 30 s = 250 s, past 210 s.
            assertThat(violations(with("give-up-checks-max-per-run", 100))).as("expected a violation naming "
                    + "lock-at-most-for").containsExactly(WORST_CASE);
        }

        @Test
        void fewer_reads_in_flight_past_the_window_should_be_refused() {
            // ceil(150 / 9) = 17 rounds x 11 s + 30 s = 217 s, past 210 s.
            assertThat(violations(with("reads-in-flight", 9))).as("expected a violation naming lock-at-most-for")
                    .containsExactly(WORST_CASE);
        }

        @Test
        void a_window_exactly_as_long_as_the_worst_case_should_pass() {
            // 195 s of worst case: a lease of 225 s with a 30 s margin leaves exactly 195 s.
            assertThat(violations(with("lock-at-most-for", Duration.ofSeconds(225)))).isEmpty();
        }

        @Test
        void a_window_a_second_short_of_the_worst_case_should_be_refused() {
            assertThat(violations(with("lock-at-most-for", Duration.ofSeconds(224))))
                    .as("expected a violation naming lock-at-most-for").containsExactly(WORST_CASE);
        }

        @Test
        void the_quickstarts_short_timings_should_break_no_rule() {
            // quickstart.md: 10 s + 20 s + ceil(110 / 10) = 11 rounds x 6 s = 96 s, inside 110 s - 5 s = 105 s.
            final ReconcileSettings quickstart = changed(change -> change.set("interval", Duration.ofMinutes(2))
                    .set("lock-at-most-for", Duration.ofSeconds(110)).set("lock-at-least-for", Duration.ofSeconds(5))
                    .set("run-margin", Duration.ofSeconds(5)).set("read-timeout", Duration.ofSeconds(5))
                    .set("give-up-checks-max-per-run", 10));
            assertThat(violations(quickstart)).isEmpty();
        }

        @Test
        void the_quickstarts_short_timings_at_the_default_most_checks_should_be_refused() {
            // At 50 checks: ceil(150 / 10) = 15 rounds x 6 s + 30 s = 120 s, past 105 s.
            final ReconcileSettings quickstart = changed(change -> change.set("interval", Duration.ofMinutes(2))
                    .set("lock-at-most-for", Duration.ofSeconds(110)).set("lock-at-least-for", Duration.ofSeconds(5))
                    .set("run-margin", Duration.ofSeconds(5)).set("read-timeout", Duration.ofSeconds(5)));
            assertThat(violations(quickstart)).as("expected a violation naming lock-at-most-for")
                    .containsExactly(WORST_CASE);
        }

        @Test
        void a_longer_read_timeout_past_the_window_should_be_refused() {
            // 15 rounds x 12 s + 30 s = 210 s fits; 15 x 13 s + 30 s = 225 s does not.
            assertThat(violations(with("read-timeout", Duration.ofSeconds(11)))).isEmpty();
            assertThat(violations(with("read-timeout", Duration.ofSeconds(12)))).as("expected a violation naming "
                    + "lock-at-most-for").containsExactly(WORST_CASE);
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

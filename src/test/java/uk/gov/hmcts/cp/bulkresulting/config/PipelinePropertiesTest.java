package uk.gov.hmcts.cp.bulkresulting.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PipelinePropertiesTest {

    private static PipelineProperties with(final String setting, final Duration value) {
        return new PipelineProperties(pick(setting, "poll-interval", value, Duration.ofSeconds(2)), 10,
                pick(setting, "claim", value, Duration.ofMinutes(2)),
                pick(setting, "processing-deadline", value, Duration.ofSeconds(90)),
                pick(setting, "send-window", value, Duration.ofSeconds(5)),
                pick(setting, "write-reserve", value, Duration.ofSeconds(5)),
                pick(setting, "idle-limit", value, Duration.ofSeconds(1)),
                pick(setting, "event-wait", value, Duration.ofSeconds(60)),
                List.of(Duration.ofSeconds(5), Duration.ofSeconds(10)), Duration.ofMinutes(2), Duration.ofMinutes(15),
                pick(setting, "connect-timeout", value, Duration.ofSeconds(2)),
                pick(setting, "read-timeout", value, Duration.ofSeconds(15)), "off");
    }

    private static Duration pick(final String setting, final String name, final Duration value, final Duration fallback) {
        return setting.equals(name) ? value : fallback;
    }

    @Test
    void the_defaults_should_pass() {
        assertThatCode(() -> with("none", null).check()).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource({
        "poll-interval, PT0S, poll-interval",
        "event-wait, PT0S, event-wait",
        "processing-deadline, PT3M, processing-deadline",
        "claim, PT95S, claim",
        "idle-limit, PT5S, idle-limit",
        "read-timeout, PT28S, processing-deadline",
        "processing-deadline, PT56.5S, processing-deadline",
        "processing-deadline, PT57S, processing-deadline",
        "send-window, PT60S, send-window",
        "send-window, PT1S, connect-timeout",
        "connect-timeout, PT6S, connect-timeout"})
    void each_unsafe_combination_should_stop_start_up_naming_the_setting(final String setting, final Duration value,
                                                                       final String named) {
        assertThatThrownBy(() -> with(setting, value).check()).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("bulkresulting.pipeline." + named);
    }

    @Test
    void the_idle_limit_should_count_in_the_time_a_runs_reads_may_take() {
        // 3 x (2 s + 15 s) + 5 s = 56 s; with the 1 s idle limit, 57 s: a deadline just above that passes.
        assertThatCode(() -> with("processing-deadline", Duration.ofMillis(57_500)).check())
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> with("processing-deadline", Duration.ofMillis(56_500)).check())
                .hasMessageContaining("write-reserve + idle-limit");
    }

    @Test
    void the_events_settings_should_refuse_non_positive_durations() {
        assertThatThrownBy(() -> new OutcomeEventsProperties(false, Duration.ZERO, 5, 100, 4, 1000, Duration.ofSeconds(30),
                Duration.ofMinutes(1), Duration.ofSeconds(2), Duration.ofSeconds(10)))
                .hasMessageContaining("bulkresulting.events.sweep-interval");
        assertThatThrownBy(() -> new OutcomeEventsProperties(false, Duration.ofMinutes(1), 5, 100, 4, 1000, Duration.ZERO,
                Duration.ofMinutes(1), Duration.ofSeconds(2), Duration.ofSeconds(10)))
                .hasMessageContaining("bulkresulting.events.redelivery-pause-cap");
        assertThatThrownBy(() -> new OutcomeEventsProperties(false, Duration.ofMinutes(1), 5, 100, 4, 1000,
                Duration.ofSeconds(30), Duration.ofMinutes(1), Duration.ofNanos(999_999), Duration.ofSeconds(10)))
                .hasMessageContaining("bulkresulting.events.lock-timeout");
        assertThatThrownBy(() -> new OutcomeEventsProperties(false, Duration.ofMinutes(1), 5, 100, 4, 1000,
                Duration.ofSeconds(30), Duration.ofMinutes(1), Duration.ZERO, Duration.ofSeconds(10)))
                .hasMessageContaining("bulkresulting.events.lock-timeout");
        assertThatThrownBy(() -> new OutcomeEventsProperties(false, Duration.ofMinutes(1), 5, 100, 4, 1000,
                Duration.ofSeconds(30), Duration.ofMinutes(1), Duration.ofSeconds(2), Duration.ofNanos(1)))
                .hasMessageContaining("bulkresulting.events.idle-in-transaction-timeout");
    }
}

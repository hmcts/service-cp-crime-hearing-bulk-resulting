package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Back-off and budget (FR-035)")
class BackoffTest {

    private final Backoff backoff = new Backoff(List.of(Duration.ofSeconds(5), Duration.ofSeconds(10),
            Duration.ofSeconds(20), Duration.ofSeconds(40)), Duration.ofMinutes(2), Duration.ofMinutes(15));

    @Test
    void delay_should_be_5_10_20_40_seconds_then_every_2_minutes() {
        assertThat(List.of(backoff.delay(1), backoff.delay(2), backoff.delay(3), backoff.delay(4), backoff.delay(5),
                backoff.delay(9))).containsExactly(Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(20),
                Duration.ofSeconds(40), Duration.ofMinutes(2), Duration.ofMinutes(2));
    }

    @Test
    void delay_before_any_try_should_be_the_repeat_and_the_budget_15_minutes() {
        assertThat(backoff.delay(0)).isEqualTo(Duration.ofMinutes(2));
        assertThat(backoff.budget()).isEqualTo(Duration.ofMinutes(15));
    }
}

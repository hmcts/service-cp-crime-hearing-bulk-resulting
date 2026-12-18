package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class SendWindowTest {

    private static final SendWindow WINDOW = new SendWindow(1_000L, Duration.ofNanos(500), 10_000_000_000L);

    @Test
    void passed_should_be_false_up_to_the_window_and_true_after_it() {
        assertThat(WINDOW.passed(1_000L)).isFalse();
        assertThat(WINDOW.passed(1_500L)).isFalse();
        assertThat(WINDOW.passed(1_501L)).isTrue();
    }

    @Test
    void the_request_timeout_should_be_the_read_timeout_while_more_time_is_left() {
        assertThat(WINDOW.requestTimeout(Duration.ofSeconds(2), 1_000L)).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void the_request_timeout_should_be_the_time_left_once_it_is_less_than_the_read_timeout() {
        assertThat(WINDOW.requestTimeout(Duration.ofSeconds(15), 7_000_000_000L)).isEqualTo(Duration.ofSeconds(3));
    }

    @Test
    void the_request_timeout_should_be_one_millisecond_once_no_time_is_left() {
        assertThat(WINDOW.requestTimeout(Duration.ofSeconds(15), 10_000_000_000L)).isEqualTo(Duration.ofMillis(1));
        assertThat(WINDOW.requestTimeout(Duration.ofSeconds(15), 11_000_000_000L)).isEqualTo(Duration.ofMillis(1));
    }
}

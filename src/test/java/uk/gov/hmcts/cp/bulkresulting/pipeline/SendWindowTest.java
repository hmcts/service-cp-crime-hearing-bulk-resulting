package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class SendWindowTest {

    private static final SendWindow WINDOW = new SendWindow(1_000L, Duration.ofNanos(500));

    @Test
    void passed_should_be_false_up_to_the_window_and_true_after_it() {
        assertThat(WINDOW.passed(1_000L)).isFalse();
        assertThat(WINDOW.passed(1_500L)).isFalse();
        assertThat(WINDOW.passed(1_501L)).isTrue();
    }
}

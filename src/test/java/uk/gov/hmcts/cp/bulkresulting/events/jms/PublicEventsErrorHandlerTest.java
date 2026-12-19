package uk.gov.hmcts.cp.bulkresulting.events.jms;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class PublicEventsErrorHandlerTest {

    @Test
    void causes_should_be_class_names_only() {
        final Throwable failure = new IllegalStateException("defendant name", new IllegalArgumentException("body"));

        assertThat(PublicEventsErrorHandler.causes(failure)).containsExactly("IllegalStateException",
                "IllegalArgumentException");
        new PublicEventsErrorHandler().handleError(failure);
    }

    @Test
    void the_event_name_should_come_from_the_listener_failure() {
        assertThat(PublicEventsErrorHandler.eventName(new ListenerFailureException("public.hearing.share-results-failed",
                new IllegalStateException()))).isEqualTo("public.hearing.share-results-failed");
        assertThat(PublicEventsErrorHandler.eventName(new IllegalStateException())).isEqualTo("unknown");
    }

    @Test
    void the_redelivery_pause_should_double_up_to_the_cap() {
        final HearingOutcomeListener.RedeliveryPause pause = new HearingOutcomeListener.RedeliveryPause(Duration.ofSeconds(30));

        assertThat(pause.pauseFor(1)).isEqualTo(Duration.ofSeconds(2));
        assertThat(pause.pauseFor(4)).isEqualTo(Duration.ofSeconds(16));
        assertThat(pause.pauseFor(5)).isEqualTo(Duration.ofSeconds(30));
        assertThat(pause.pauseFor(0)).isEqualTo(Duration.ofSeconds(1));
    }
}

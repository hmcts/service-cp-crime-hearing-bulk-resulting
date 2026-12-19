package uk.gov.hmcts.cp.bulkresulting.scheduling;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.AvailabilityState;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.SmartLifecycle;

class ReadinessPollGateTest {

    private final ReadinessPollGate gate = new ReadinessPollGate();

    private void publish(final AvailabilityState state) {
        gate.onApplicationEvent(new AvailabilityChangeEvent<>(this, state));
    }

    @Test
    void the_gate_should_open_on_accepting_traffic_and_shut_on_refusing_it() {
        gate.start();
        assertThat(gate.open()).as("shut until the application accepts traffic").isFalse();

        publish(ReadinessState.ACCEPTING_TRAFFIC);
        assertThat(gate.open()).isTrue();
        publish(LivenessState.BROKEN);
        assertThat(gate.open()).as("a liveness change leaves it as it was").isTrue();
        publish(ReadinessState.REFUSING_TRAFFIC);
        assertThat(gate.open()).isFalse();
        publish(ReadinessState.ACCEPTING_TRAFFIC);
        assertThat(gate.open()).isTrue();
    }

    @Test
    void accepting_traffic_before_start_should_open_the_gate_only_once_started() {
        publish(ReadinessState.ACCEPTING_TRAFFIC);
        assertThat(gate.open()).as("not started yet").isFalse();

        gate.start();

        assertThat(gate.open()).isTrue();
    }

    @Test
    void the_gate_should_shut_when_the_context_stops_before_the_web_server() {
        gate.start();
        publish(ReadinessState.ACCEPTING_TRAFFIC);
        assertThat(gate.isRunning()).isTrue();

        gate.stop();

        assertThat(gate.open()).isFalse();
        assertThat(gate.isRunning()).isFalse();
        assertThat(gate.getPhase()).as("the last phase stops first").isEqualTo(SmartLifecycle.DEFAULT_PHASE);
    }
}

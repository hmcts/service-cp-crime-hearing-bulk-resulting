package uk.gov.hmcts.cp.bulkresulting.scheduling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.cp.bulkresulting.scheduling.ConfiguredDispatchGate.Mode;

class ConfiguredDispatchGateTest {

    private final AtomicBoolean active = new AtomicBoolean();

    @Test
    void off_should_never_open() {
        active.set(true);

        assertThat(new ConfiguredDispatchGate(Mode.OFF, active::get, true).open()).isFalse();
    }

    @Test
    void on_should_open_only_while_the_source_is_active() {
        final ConfiguredDispatchGate gate = new ConfiguredDispatchGate(Mode.ON, active::get, false);

        assertThat(gate.open()).isFalse();
        active.set(true);
        assertThat(gate.open()).isTrue();
    }

    @Test
    void on_with_any_default_in_place_should_stop_start_up_naming_the_setting() {
        assertThatThrownBy(() -> new ConfiguredDispatchGate(Mode.ON, active::get, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("bulkresulting.pipeline.dispatch");
    }

    @Test
    void unguarded_should_open_without_the_source() {
        assertThat(new ConfiguredDispatchGate(Mode.UNGUARDED, active::get, true).open()).isTrue();
    }

    @Test
    void mode_should_parse_the_three_values_and_refuse_any_other() {
        assertThat(Mode.fromValue(" Off ")).isEqualTo(Mode.OFF);
        assertThat(Mode.fromValue("unguarded")).isEqualTo(Mode.UNGUARDED);
        assertThatThrownBy(() -> Mode.fromValue("yes")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("bulkresulting.pipeline.dispatch");
    }
}

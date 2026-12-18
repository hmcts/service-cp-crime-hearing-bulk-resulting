package uk.gov.hmcts.cp.bulkresulting.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DispatchGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PollGate;

/** 004's hook defaults give way to a bean the service, or 007, supplies (plan.md, Seams with 007). */
class PipelineDefaultsAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(PipelineDefaultsAutoConfiguration.class))
            .withBean(DispatchGate.class, () -> mock(DispatchGate.class));

    @Test
    void a_supplied_poll_gate_and_observers_should_replace_the_defaults() {
        final PollGate gate = () -> true;
        final PipelineObserver pipelineObserver = new PipelineObserver() {
        };
        final CallObserver callObserver = new CallObserver() {
        };

        runner.withBean(PollGate.class, () -> gate)
                .withBean(PipelineObserver.class, () -> pipelineObserver)
                .withBean(CallObserver.class, () -> callObserver)
                .run(context -> {
                    assertThat(context).hasSingleBean(PollGate.class).hasSingleBean(PipelineObserver.class)
                            .hasSingleBean(CallObserver.class);
                    assertThat(context.getBean(PollGate.class)).isSameAs(gate);
                    assertThat(context.getBean(PipelineObserver.class)).isSameAs(pipelineObserver);
                    assertThat(context.getBean(CallObserver.class)).isSameAs(callObserver);
                });
    }
}

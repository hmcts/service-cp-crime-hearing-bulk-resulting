package uk.gov.hmcts.cp.bulkresulting.scheduling;

import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.ApplicationListener;
import org.springframework.context.SmartLifecycle;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PollGate;

/**
 * 004's default poll gate (plan.md, Readiness): open once the application accepts traffic, shut when
 * it refuses traffic or the context stops. A {@code SmartLifecycle} in the last phase, so it shuts
 * before the web server stops; a run under way finishes or its claim expires. A liveness change
 * leaves it as it was. 007 replaces it.
 */
public class ReadinessPollGate implements PollGate, SmartLifecycle, ApplicationListener<AvailabilityChangeEvent<?>> {

    private volatile boolean accepting;
    private volatile boolean running;

    @Override
    public boolean open() {
        return running && accepting;
    }

    @Override
    public void onApplicationEvent(final AvailabilityChangeEvent<?> event) {
        if (event.getState() instanceof ReadinessState readiness) {
            accepting = readiness == ReadinessState.ACCEPTING_TRAFFIC;
        }
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return DEFAULT_PHASE;
    }
}

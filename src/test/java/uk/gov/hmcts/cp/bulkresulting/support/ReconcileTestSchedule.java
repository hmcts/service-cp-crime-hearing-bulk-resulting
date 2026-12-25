package uk.gov.hmcts.cp.bulkresulting.support;

import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * Test only: keeps 006's reconcile firing out of every application context a test starts, unless the
 * test sets the interval itself. Spring caches test contexts for the whole suite, so the five-minute
 * default would otherwise fire runs inside suites that never asked for them. The interval is set to
 * one hour, below the test's own properties, system properties and the environment, and above
 * {@code application.yaml}. {@code ApplicationContextRunner} tests do not run environment
 * post-processors, so the start-up check's own tests still see the shipped default.
 */
public class ReconcileTestSchedule implements EnvironmentPostProcessor {

    private static final String NAME = "reconcileTestSchedule";

    @Override
    public void postProcessEnvironment(final ConfigurableEnvironment environment, final SpringApplication application) {
        final MapPropertySource schedule = new MapPropertySource(NAME,
                Map.of("bulkresulting.reconcile.interval", "1h"));
        final String systemEnvironment = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        if (environment.getPropertySources().contains(systemEnvironment)) {
            environment.getPropertySources().addAfter(systemEnvironment, schedule);
        } else {
            environment.getPropertySources().addLast(schedule);
        }
    }
}

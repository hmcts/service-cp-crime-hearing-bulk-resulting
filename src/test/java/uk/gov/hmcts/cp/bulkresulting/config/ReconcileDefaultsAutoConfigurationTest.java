package uk.gov.hmcts.cp.bulkresulting.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.NoOpReconcileObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileObserver;

/** 006's hook default gives way to a bean the service, or 007, supplies (plan.md, Logging). */
@DisplayName("006's reconcile observer default (plan: Logging)")
class ReconcileDefaultsAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ReconcileDefaultsAutoConfiguration.class));

    @Test
    void with_no_replacement_the_default_should_be_the_no_op_observer() {
        runner.run(context -> {
            assertThat(context).hasNotFailed().as("no bean of type ReconcileObserver")
                    .hasSingleBean(ReconcileObserver.class);
            assertThat(context).getBean(ReconcileObserver.class).isInstanceOf(NoOpReconcileObserver.class);
        });
    }

    @Test
    void a_supplied_reconcile_observer_should_replace_the_default() {
        final ReconcileObserver supplied = mock(ReconcileObserver.class);

        runner.withBean(ReconcileObserver.class, () -> supplied).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(ReconcileObserver.class);
            assertThat(context.getBean(ReconcileObserver.class)).isSameAs(supplied);
        });
    }

    @Test
    void the_auto_configuration_should_be_registered_after_005s() {
        final List<String> registered = ImportCandidates.load(AutoConfiguration.class,
                ReconcileDefaultsAutoConfigurationTest.class.getClassLoader()).getCandidates();

        assertThat(registered).as("006's defaults registered").contains(ReconcileDefaultsAutoConfiguration.class.getName());
        assertThat(registered.indexOf(ReconcileDefaultsAutoConfiguration.class.getName())).as("after 005's")
                .isGreaterThan(registered.indexOf(OutcomeEventsDefaultsAutoConfiguration.class.getName()));
    }
}

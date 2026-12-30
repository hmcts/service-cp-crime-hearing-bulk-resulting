package uk.gov.hmcts.cp.bulkresulting.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.spi.ILoggingEvent;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.reconcile.HearingRecordReader;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileDecider;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileSettings;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;

/**
 * The transactions reconcile's changes run in (006 plan.md, Run, lock and fence): each fenced change and the move to
 * UNCONFIRMED always in a new transaction at {@code READ COMMITTED}, whatever the data source's default, as the
 * re-checks under a row's lock (a slot's holder, the active rows) rely on reading what committed before the lock.
 */
@DisplayName("Reconcile's transactions: always new, at READ COMMITTED (plan: Run, lock and fence)")
class ReconcileConfigurationTest {

    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);

    @Test
    @DisplayName("A fenced change runs in a new transaction at READ COMMITTED")
    void fence_transactions_should_be_new_and_read_committed() {
        final TransactionTemplate fence = ReconcileConfiguration.fenceTransactions(transactionManager);

        assertThat(fence.getPropagationBehavior()).as("always a new transaction")
                .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        assertThat(fence.getIsolationLevel()).as("READ COMMITTED, as the move's Javadoc says the fence's is")
                .isEqualTo(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Test
    @DisplayName("The move to UNCONFIRMED runs in a new transaction at READ COMMITTED, as the fence's")
    void move_transactions_should_be_new_and_read_committed() {
        final TransactionTemplate move = ReconcileConfiguration.moveTransactions(transactionManager);

        assertThat(move.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        assertThat(move.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Test
    @DisplayName("A failure escaping a run is classified as the fence classifies it: the first SQLSTATE in its causes, "
            + "or none")
    void failure_sqlstate_should_be_the_fences() {
        final Function<Throwable, String> classifier = ReconcileConfiguration.failureSqlState();

        assertThat(classifier.apply(new DataAccessResourceFailureException("synthetic",
                new SQLException("synthetic", "08006")))).as("the query's SQLSTATE").isEqualTo("08006");
        assertThat(classifier.apply(new IllegalStateException("synthetic"))).as("no SQLSTATE").isNull();
    }

    @Test
    @DisplayName("The runner bean is given that classifier: a store query failing with a SQLSTATE puts it on the run "
            + "line")
    void runner_bean_should_put_a_failed_querys_sqlstate_on_the_run_line() {
        final ReconcileStore store = mock(ReconcileStore.class);
        when(store.unconfirmed()).thenThrow(new DataAccessResourceFailureException("synthetic",
                new SQLException("synthetic", "08006")));
        final ReconcileSettingsValidator validator = mock(ReconcileSettingsValidator.class);
        when(validator.settings()).thenReturn(new ReconcileSettings(Duration.ofMinutes(5), Duration.ofMinutes(30),
                Duration.ofSeconds(255), Duration.ofSeconds(30), Duration.ofSeconds(30), Duration.ofSeconds(2),
                Duration.ofSeconds(10), 10, 10, 50, Duration.ofHours(24), Duration.ofSeconds(60)));
        final ReconcileRunner runner = new ReconcileConfiguration().reconcileRunner(store,
                mock(HearingRecordReader.class), new ReconcileDecider(), mock(ReconcileObserver.class), validator);
        final Instant lockedAt = Instant.parse("2026-12-01T10:00:00Z");
        final RunLease lease = new RunLease(lockedAt, lockedAt.plusSeconds(255),
                "pod-a/0f0f0f0f-0000-4000-8000-00000000c001", Duration.ofSeconds(30), System.nanoTime());

        final List<ILoggingEvent> events;
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            catchThrowable(() -> runner.run(lease));
            events = capture.quietEvents();
        }

        assertThat(events.stream().filter(event -> "job run finished".equals(event.getMessage())).toList())
                .singleElement().satisfies(line -> assertThat(line.getMDCPropertyMap())
                        .containsEntry("sqlState", "08006"));
    }
}

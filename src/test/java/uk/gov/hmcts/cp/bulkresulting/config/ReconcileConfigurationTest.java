package uk.gov.hmcts.cp.bulkresulting.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.sql.SQLException;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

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
}

package uk.gov.hmcts.cp.bulkresulting.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SQLExceptionSubclassTranslator;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.HearingRowRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;

/**
 * The move to UNCONFIRMED's answer to a database failure, classified by its first SQLSTATE as
 * {@link RunFence} classifies (006 plan.md, Expired waits): a lock not available ({@code 55P03}), a
 * statement timeout ({@code 57014}), a deadlock ({@code 40P01}) or the idle limit ({@code 25P03}) is a
 * lost move; any other failure, one with no SQLSTATE included, propagates. Each failure is as
 * {@code JdbcTemplate} gives it in spring-jdbc 7.1 with no {@code sql-error-codes.xml} (as here):
 * translated by {@link SQLExceptionSubclassTranslator}, else an {@link UncategorizedSQLException}, as
 * {@code 55P03} and {@code 25P03} are.
 */
class JdbcReconcileStoreMoveTest {

    private static final HearingRowRef ROW = new HearingRowRef(UUID.randomUUID(), UUID.randomUUID());
    private static final Duration ANY = Duration.ofSeconds(1);
    private static final SQLExceptionSubclassTranslator TRANSLATOR = new SQLExceptionSubclassTranslator();

    private static JdbcReconcileStore failingWith(final RuntimeException failure) {
        final TransactionTemplate transactions = mock(TransactionTemplate.class);
        when(transactions.execute(any())).thenThrow(failure);
        return new JdbcReconcileStore(mock(JdbcClient.class), transactions, ANY, ANY, ANY, ANY, ANY,
                mock(RunFence.class), mock(PipelineObserver.class), 10);
    }

    private static SQLException sqlState(final String state) {
        return new SQLException("synthetic", state);
    }

    /** The failure as JdbcClient throws it for a statement that failed with the SQLSTATE. */
    private static DataAccessException translated(final String state) {
        final SQLException failure = sqlState(state);
        final DataAccessException translated = TRANSLATOR.translate("move", "SELECT", failure);
        return translated == null ? new UncategorizedSQLException("move", "SELECT", failure) : translated;
    }

    /** The move's answer, asserted to come back with no failure escaping. */
    private static boolean answer(final RuntimeException failure) {
        final AtomicBoolean moved = new AtomicBoolean(true);
        final Throwable escaped = catchThrowable(() -> moved.set(failingWith(failure)
                .moveToUnconfirmed(ROW, 3, UUID.randomUUID())));
        assertThat(escaped).as("no failure escapes the move").isNull();
        return moved.get();
    }

    @Nested
    @DisplayName("A lock, statement or idle bound, or a deadlock: a lost move")
    class LostMove {

        @Test
        @DisplayName("55P03 (lock not available), which spring-jdbc 7.1 leaves uncategorised, is a lost move")
        void moveToUnconfirmed_lockNotAvailable_should_be_lost() {
            final DataAccessException failure = translated("55P03");

            assertThat(failure).as("as spring-jdbc 7.1 gives it").isInstanceOf(UncategorizedSQLException.class);
            assertThat(answer(failure)).isFalse();
        }

        @Test
        @DisplayName("57014 (statement timeout) is a lost move")
        void moveToUnconfirmed_statementTimeout_should_be_lost() {
            assertThat(answer(translated("57014"))).isFalse();
        }

        @Test
        @DisplayName("40P01 (deadlock) is a lost move")
        void moveToUnconfirmed_deadlock_should_be_lost() {
            assertThat(answer(translated("40P01"))).isFalse();
        }

        @Test
        @DisplayName("25P03 (idle limit), read from the failure a failed rollback overrode, is a lost move")
        void moveToUnconfirmed_idleLimitMet_should_be_lost() {
            final TransactionSystemException rollbackFailed = new TransactionSystemException("rollback failed",
                    sqlState("08003"));
            rollbackFailed.initApplicationException(translated("25P03"));

            assertThat(answer(rollbackFailed)).isFalse();
        }
    }

    @Nested
    @DisplayName("Any other failure: propagates unchanged")
    class Propagated {

        @Test
        @DisplayName("23505 (unique violation) propagates")
        void moveToUnconfirmed_uniqueViolation_should_propagate() {
            final DataAccessException duplicate = translated("23505");

            assertThatThrownBy(() -> failingWith(duplicate).moveToUnconfirmed(ROW, 3, UUID.randomUUID()))
                    .isSameAs(duplicate);
        }

        @Test
        @DisplayName("40001 (serialisation failure) propagates, even in a lock failure's type")
        void moveToUnconfirmed_serialisationFailure_should_propagate() {
            final DataAccessException serialisation = translated("40001");

            assertThat(catchThrowable(() -> failingWith(serialisation).moveToUnconfirmed(ROW, 3, UUID.randomUUID())))
                    .as("40001 (in a lock failure's type) is not one of the four").isSameAs(serialisation);
        }

        @Test
        @DisplayName("A database failure with no SQLSTATE in its cause chain propagates")
        void moveToUnconfirmed_dataAccessFailureWithNoSqlState_should_propagate() {
            final DataAccessException noConnection = new CannotGetJdbcConnectionException("synthetic");

            assertThat(catchThrowable(() -> failingWith(noConnection).moveToUnconfirmed(ROW, 3, UUID.randomUUID())))
                    .as("no SQLSTATE: not a lost move").isSameAs(noConnection);
        }

        @Test
        @DisplayName("A transaction failure with no SQLSTATE in its cause chain propagates")
        void moveToUnconfirmed_transactionFailureWithNoSqlState_should_propagate() {
            final TransactionSystemException commitFailed = new TransactionSystemException("synthetic");

            assertThat(catchThrowable(() -> failingWith(commitFailed).moveToUnconfirmed(ROW, 3, UUID.randomUUID())))
                    .as("no SQLSTATE: not a lost move").isSameAs(commitFailed);
        }
    }
}

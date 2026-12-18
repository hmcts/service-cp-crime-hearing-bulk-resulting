package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcHearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.FinalOutcome;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 004 User Story 5 against the row store and a real PostgreSQL: faults while a claim is held. This
 * slice covers the transaction bounds (plan.md, Transaction bounds): every transaction run under a
 * claim is bounded from the claim's processing deadline D, by the worker's monotonic clock before
 * each statement and by {@code lock_timeout} and {@code statement_timeout} computed by the server from
 * D and {@code clock_timestamp()}. Later phases (T041) add the rest of User Story 5. Every fixture is
 * synthetic.
 */
@Testcontainers
@SpringBootTest(properties = "bulkresulting.pipeline.poll-interval=1h")
class FaultIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private final UUID hearing = UUID.randomUUID();

    @BeforeEach
    void reset() {
        PipelineRows.clear(jdbc);
        PipelineRows.batch(jdbc, "NOT_PRESENT");
        PipelineRows.row(jdbc, hearing, "PENDING", null, "");
    }

    /**
     * A row store whose claims carry a short processing deadline.
     *
     * @param deadline     the processing deadline
     * @param writeReserve the write reserve
     * @param idleLimit    the idle limit
     * @return the store
     */
    private JdbcHearingRows store(final Duration deadline, final Duration writeReserve, final Duration idleLimit) {
        return new JdbcHearingRows(jdbc, new TransactionTemplate(transactionManager), new JdbcHearingRows.Settings(
                Duration.ofMinutes(2), deadline, Duration.ofMinutes(15), writeReserve, idleLimit, 10),
                new NoOpPipelineObserver());
    }

    private PipelineRow claim(final JdbcHearingRows rows) {
        final List<PipelineRow> claimed = rows.claim("fault-it", 1, Set.of(BULK));
        assertThat(claimed).hasSize(1);
        return claimed.getFirst();
    }

    private Map<String, Object> stored() {
        return PipelineRows.read(jdbc, hearing);
    }

    @Nested
    @DisplayName("Transaction bounds (plan.md)")
    class TransactionBounds {

        @Test
        void a_lock_wait_that_would_outlast_the_deadline_should_end_by_the_allowance() throws SQLException {
            final JdbcHearingRows rows = store(Duration.ofSeconds(3), Duration.ofMillis(2500), Duration.ofMillis(500));
            final PipelineRow row = claim(rows);
            final long claimed = System.nanoTime();
            final Map<String, Object> before = stored();

            try (Connection holder = dataSource.getConnection()) {
                holder.setAutoCommit(false);
                try (PreparedStatement lock = holder.prepareStatement(
                        "SELECT bulk_id FROM bulk_resulting WHERE bulk_id = ? FOR UPDATE")) {
                    lock.setObject(1, BULK);
                    lock.executeQuery().close();
                }
                assertThatThrownBy(() -> rows.finish(row, row.rowVersion(), FinalOutcome.DEPENDENCY_UNAVAILABLE, null))
                        .as("lock_timeout and statement_timeout share the allowance; either may end the wait")
                        .isInstanceOfAny(PessimisticLockingFailureException.class, QueryTimeoutException.class);
                holder.rollback();
            }

            assertThat(Duration.ofNanos(System.nanoTime() - claimed))
                    .as("the wait ends at D less the write reserve, 0.5 s after the claim, not a whole write reserve")
                    .isLessThan(Duration.ofMillis(1500));
            assertThat(stored()).isEqualTo(before);
        }

        @Test
        void a_transaction_with_no_time_left_on_the_monotonic_clock_should_not_start() throws InterruptedException {
            final JdbcHearingRows rows = store(Duration.ofMillis(1500), Duration.ofMillis(1000), Duration.ofMillis(200));
            final PipelineRow row = claim(rows);
            final Map<String, Object> before = stored();
            TimeUnit.MILLISECONDS.sleep(700);

            assertThat(rows.finish(row, row.rowVersion(), FinalOutcome.DEPENDENCY_UNAVAILABLE, null))
                    .as("D (1.5 s) has not passed, but D less the write reserve (0.5 s) has").isFalse();
            assertThat(rows.release(row, row.rowVersion())).isFalse();
            assertThat(stored()).isEqualTo(before);
            assertThat(stored()).containsEntry("status", "IN_PROGRESS").containsEntry("unclaimed", false);
        }

        @Test
        void a_write_with_time_left_should_be_made() {
            final JdbcHearingRows rows = store(Duration.ofSeconds(3), Duration.ofMillis(1000), Duration.ofMillis(200));
            final PipelineRow row = claim(rows);

            assertThat(rows.finish(row, row.rowVersion(), FinalOutcome.DEPENDENCY_UNAVAILABLE, null)).isTrue();
            assertThat(stored()).containsEntry("status", "TECHNICAL_FAILURE")
                    .containsEntry("failure_code", "DEPENDENCY_UNAVAILABLE").containsEntry("unclaimed", true);
        }
    }
}

package uk.gov.hmcts.cp.bulkresulting.events.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.transaction.TransactionSystemException;

class TransientLockRetryTest {

    private static final int SUCCEEDING_TRY = 3;
    private static final int FIRST_TRY = 1;

    private final List<Integer> pauses = new ArrayList<>();
    private final TransientLockRetry retry = new TransientLockRetry(pauses::add);

    @AfterEach
    void clearInterrupt() {
        Thread.interrupted();
    }

    private static RuntimeException failure(final String sqlState) {
        final SQLException sql = new SQLException("synthetic", sqlState);
        return switch (sqlState) {
            case "40P01" -> new PessimisticLockingFailureException("deadlock", sql);
            case "40001" -> new CannotAcquireLockException("serialisation", sql);
            case "55P03" -> new UncategorizedSQLException("lock", "SELECT 1", sql);
            default -> new DataIntegrityViolationException("other", sql);
        };
    }

    @ParameterizedTest
    @ValueSource(strings = {"40P01", "40001"})
    void a_deadlock_or_serialisation_failure_should_be_tried_again_up_to_three_times_then_thrown(final String state) {
        final AtomicInteger tries = new AtomicInteger();
        final RuntimeException failed = failure(state);

        assertThatThrownBy(() -> retry.run(() -> {
            tries.incrementAndGet();
            throw failed;
        })).isSameAs(failed);
        assertThat(tries).hasValue(4);
        assertThat(pauses).containsExactly(1, 2, 3);
    }

    @Test
    void a_lock_timeout_should_be_tried_again_once_then_thrown() {
        final AtomicInteger tries = new AtomicInteger();
        final RuntimeException failed = failure("55P03");

        assertThatThrownBy(() -> retry.run(() -> {
            tries.incrementAndGet();
            throw failed;
        })).isSameAs(failed);
        assertThat(tries).hasValue(2);
    }

    @Test
    void a_failure_that_succeeds_on_a_retry_should_answer_that_try() {
        final AtomicInteger tries = new AtomicInteger();

        assertThat(retry.run(() -> {
            if (tries.incrementAndGet() < SUCCEEDING_TRY) {
                throw failure("40P01");
            }
            return "done";
        })).isEqualTo("done");
        assertThat(tries).hasValue(3);
    }

    @Test
    void a_failure_at_commit_wrapped_by_the_transaction_manager_should_be_classified_by_its_cause() {
        final AtomicInteger tries = new AtomicInteger();

        assertThat(retry.run(() -> {
            if (tries.incrementAndGet() == FIRST_TRY) {
                throw new TransactionSystemException("commit failed", new SQLException("synthetic", "40001"));
            }
            return tries.get();
        })).isEqualTo(2);
    }

    @Test
    void any_other_failure_should_be_thrown_with_no_retry() {
        final AtomicInteger tries = new AtomicInteger();
        final RuntimeException other = failure("23505");
        final IllegalStateException plain = new IllegalStateException("synthetic");

        assertThatThrownBy(() -> retry.run(() -> {
            tries.incrementAndGet();
            throw other;
        })).isSameAs(other);
        assertThatThrownBy(() -> retry.run(() -> {
            tries.incrementAndGet();
            throw plain;
        })).isSameAs(plain);
        assertThat(tries).hasValue(2);
        assertThat(pauses).isEmpty();
    }

    @Test
    void an_interrupted_pause_should_restore_the_flag_and_throw_the_failure_with_no_further_try() {
        final AtomicInteger tries = new AtomicInteger();
        final RuntimeException failed = failure("40P01");
        final TransientLockRetry interrupted = new TransientLockRetry(next -> {
            throw new InterruptedException("synthetic");
        });

        assertThatThrownBy(() -> interrupted.run(() -> {
            tries.incrementAndGet();
            throw failed;
        })).isSameAs(failed);
        assertThat(tries).hasValue(1);
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    @Test
    void a_bound_under_one_millisecond_should_be_refused() {
        assertThatThrownBy(() -> new TransientLockRetry.Bounds(Duration.ofNanos(999_999), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TransientLockRetry.Bounds(Duration.ofSeconds(1), Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

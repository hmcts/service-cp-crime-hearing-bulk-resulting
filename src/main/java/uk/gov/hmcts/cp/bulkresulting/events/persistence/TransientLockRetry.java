package uk.gov.hmcts.cp.bulkresulting.events.persistence;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Runs one of 005's applying transactions again when it lost a lock (005 plan.md, Applying). A
 * deadlock ({@code 40P01}) or a serialisation failure ({@code 40001}) is tried again up to
 * {@link #RETRIES} times; a lock wait past the transaction's {@code lock_timeout} ({@code 55P03}) at
 * most {@link #LOCK_TIMEOUT_RETRIES} time, as its wait is already long. The failure is classified by the
 * PostgreSQL SQLSTATE found on its cause chain, so it does not depend on the exception Spring's
 * translator chose, nor on a failure at commit being wrapped by the transaction manager. Each try is a
 * whole transaction of its own, rolled back before the next. Once the budget is used up, or for any
 * other failure, the failure is thrown as it was. An interrupted pause restores the interrupt flag and
 * throws the last failure, with no further try.
 */
public final class TransientLockRetry {

    /** The most tries after the first. */
    public static final int RETRIES = 3;
    /** The most of those tries after a lock timeout. */
    public static final int LOCK_TIMEOUT_RETRIES = 1;
    /** A short jittered pause, tens of milliseconds, before each retry. */
    public static final Pause JITTERED = retry -> Thread.sleep(ThreadLocalRandom.current().nextLong(10, 60));
    private static final String LOCK_NOT_AVAILABLE = "55P03";
    private static final Set<String> TRANSIENT = Set.of("40P01", "40001", LOCK_NOT_AVAILABLE);
    private static final int MAX_CAUSES = 32;

    private final Pause pause;

    /**
     * Creates the retry.
     *
     * @param pause before each retry
     */
    public TransientLockRetry(final Pause pause) {
        this.pause = pause;
    }

    /**
     * Runs the work, again on a transient lock failure within the budget.
     *
     * @param work one whole transaction
     * @param <T>  its answer
     * @return the answer of the try that ended without such a failure
     */
    @SuppressWarnings("PMD.AvoidCatchingGenericException") // Spring's translated exceptions are all unchecked.
    public <T> T run(final Supplier<T> work) {
        int retries = 0;
        int lockTimeoutRetries = 0;
        while (true) {
            try {
                return work.get();
            } catch (final RuntimeException failed) {
                final Optional<String> state = transientState(failed);
                final boolean lockTimeout = state.filter(LOCK_NOT_AVAILABLE::equals).isPresent();
                if (state.isEmpty() || retries >= RETRIES || lockTimeout && lockTimeoutRetries >= LOCK_TIMEOUT_RETRIES) {
                    throw failed;
                }
                retries++;
                lockTimeoutRetries += lockTimeout ? 1 : 0;
                pauseBefore(retries, failed);
            }
        }
    }

    private void pauseBefore(final int retry, final RuntimeException failed) {
        try {
            pause.before(retry);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw failed;
        }
    }

    /**
     * Whether a failure is a transient lock failure, by the SQLSTATE on its cause chain.
     *
     * @param failure the failure
     * @return true for 40P01, 40001 and 55P03
     */
    public static boolean transientLockFailure(final Throwable failure) {
        return transientState(failure).isPresent();
    }

    private static Optional<String> transientState(final Throwable failure) {
        Throwable cause = failure;
        Optional<String> found = Optional.empty();
        for (int depth = 0; cause != null && found.isEmpty() && depth < MAX_CAUSES; depth++) {
            if (cause instanceof SQLException sql && TRANSIENT.contains(sql.getSQLState())) {
                found = Optional.of(sql.getSQLState());
            }
            cause = cause.getCause();
        }
        return found;
    }

    /**
     * Bounds the transaction, transaction-local, in one statement run first: {@code lock_timeout} and
     * {@code idle_in_transaction_session_timeout}; never {@code statement_timeout}.
     *
     * @param jdbcClient the JDBC client
     * @param bounds     the two timeouts
     */
    public static void bound(final JdbcClient jdbcClient, final Bounds bounds) {
        jdbcClient.sql("""
                        SELECT set_config('lock_timeout', :lockTimeout, true),
                               set_config('idle_in_transaction_session_timeout', :idle, true)""")
                .param("lockTimeout", bounds.lockTimeout().toMillis() + "ms")
                .param("idle", bounds.idleInTransaction().toMillis() + "ms")
                .query((rs, rowNum) -> rowNum)
                .list();
    }

    /**
     * The bounds of each of 005's transactions.
     *
     * @param lockTimeout       the longest lock wait, at least one millisecond
     * @param idleInTransaction the longest idle time inside a transaction, at least one millisecond
     */
    public record Bounds(Duration lockTimeout, Duration idleInTransaction) {

        /** The defaults: a 2 s lock wait, 10 s idle in a transaction. */
        public static final Bounds DEFAULTS = new Bounds(Duration.ofSeconds(2), Duration.ofSeconds(10));

        /**
         * Checks both (a sub-millisecond value would be set as 0ms, which PostgreSQL reads as no timeout).
         *
         * @param lockTimeout       lock
         * @param idleInTransaction idle
         */
        public Bounds {
            if (lockTimeout.toMillis() < 1 || idleInTransaction.toMillis() < 1) {
                throw new IllegalArgumentException("A transaction bound must be at least one millisecond");
            }
        }
    }

    /** Pauses before a retry. */
    @FunctionalInterface
    public interface Pause {

        /**
         * Pauses.
         *
         * @param retry the retry about to be made, from 1
         * @throws InterruptedException when interrupted
         */
        void before(int retry) throws InterruptedException;
    }
}

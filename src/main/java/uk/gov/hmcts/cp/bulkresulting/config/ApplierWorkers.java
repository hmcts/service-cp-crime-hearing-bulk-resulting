package uk.gov.hmcts.cp.bulkresulting.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * The outcome events applier's workers (005 plan.md, Applying): a fixed number of threads taking kept
 * events from a bounded queue, so the listener thread never waits on an application or its STATE "207"
 * read. A task refused (the queue full, or the workers stopping) is the caller's to leave to the sweep.
 *
 * <p>A {@code SmartLifecycle} one phase below the JMS listener registry's, so on shutdown the listener
 * stops taking messages first; then these workers take no more, drop the applications still queued and
 * drain the applications under way for up to the drain time, while the data source and the HTTP client, which are destroyed only after every
 * lifecycle has stopped, are still there. An application not finished by then, or never started, stays
 * RECEIVED for the sweep of another instance or of the next start.</p>
 */
public class ApplierWorkers implements SmartLifecycle, AutoCloseable {

    /** One phase below {@code JmsListenerEndpointRegistry}'s (the default phase), so it stops after it. */
    public static final int PHASE = DEFAULT_PHASE - 1;

    private static final Logger LOGGER = LoggerFactory.getLogger(ApplierWorkers.class);

    private final ThreadPoolExecutor pool;
    private final Duration drain;
    private volatile boolean running;

    /**
     * Creates the workers, started.
     *
     * @param parallelism   the worker threads
     * @param queueCapacity the tasks that may wait for a worker
     * @param drain         how long a stop waits for the applications under way
     */
    public ApplierWorkers(final int parallelism, final int queueCapacity, final Duration drain) {
        this.pool = new ThreadPoolExecutor(parallelism, parallelism, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity), Thread.ofPlatform().name("outcome-applier-", 1).factory(),
                new ThreadPoolExecutor.AbortPolicy());
        this.drain = drain;
    }

    /**
     * Hands one task to a worker.
     *
     * @param task the task
     * @throws RejectedExecutionException when the queue is full or the workers are stopping
     */
    public void execute(final Runnable task) {
        pool.execute(task);
    }

    @Override
    public void start() {
        running = true;
    }

    /**
     * Takes no more tasks, drops the queued ones (each event is already RECEIVED and due, so the sweep of
     * another instance or of the next start applies it) and waits up to the drain time only for the
     * applications under way; any left then are interrupted.
     */
    @Override
    public void stop() {
        running = false;
        pool.shutdown();
        final List<Runnable> dropped = new ArrayList<>();
        pool.getQueue().drainTo(dropped);
        if (!dropped.isEmpty()) {
            LOGGER.info("Outcome applier workers stopping, queued applications left for the sweep: dropped={}",
                    dropped.size());
        }
        try {
            if (!pool.awaitTermination(drain.toMillis(), TimeUnit.MILLISECONDS)) {
                final int left = pool.shutdownNow().size();
                LOGGER.warn("Outcome applier workers stopped before draining, left for the sweep: queued={}", left);
            }
        } catch (final InterruptedException interrupted) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }

    /** Stops the workers at once if no lifecycle stop has (a context that never started). */
    @Override
    public void close() {
        pool.shutdownNow();
    }

    /* default */ boolean terminated() {
        return pool.isTerminated();
    }
}

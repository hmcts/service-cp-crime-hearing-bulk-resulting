package uk.gov.hmcts.cp.bulkresulting.search;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Runs one call per item with at most a fixed number in flight, starting them in the items' order,
 * and returns the results in that order.
 *
 * <p>Once one call has failed, calls not yet started are skipped and those under way are awaited;
 * then the failure of the earliest failing item, in item order, is rethrown unchanged (not the
 * first to finish).</p>
 */
public class BoundedParallel {

    private final ExecutorService executor;
    private final int parallelism;

    /**
     * Creates the runner.
     *
     * @param executor    the executor the calls run on
     * @param parallelism the most calls in flight at once
     */
    public BoundedParallel(final ExecutorService executor, final int parallelism) {
        this.executor = executor;
        this.parallelism = parallelism;
    }

    /**
     * Maps every item.
     *
     * @param items the items
     * @param call  the call for one item
     * @param <T>   the item type
     * @param <R>   the result type
     * @return the results, in the items' order
     */
    public <T, R> List<R> map(final List<T> items, final Function<T, R> call) {
        final MapRun<T, R> run = new MapRun<>(items, call);
        final int workers = Math.min(parallelism, items.size());
        final CompletableFuture<?>[] futures = new CompletableFuture<?>[workers];
        for (int worker = 0; worker < workers; worker++) {
            futures[worker] = CompletableFuture.runAsync(run::work, executor);
        }
        // A worker records its calls' runtime failures; only an Error escapes one, and is rethrown as it was.
        try {
            CompletableFuture.allOf(futures).join();
        } catch (final CompletionException stopped) {
            if (stopped.getCause() instanceof Error error) {
                throw error;
            }
            throw stopped;
        }
        return run.results();
    }

    /** One run of {@link BoundedParallel#map}: the next item to start, and each item's result or failure. */
    private static final class MapRun<T, R> {

        private final List<T> items;
        private final Function<T, R> call;
        private final AtomicInteger next = new AtomicInteger();
        private final AtomicBoolean failed = new AtomicBoolean();
        private final Object[] resultByItem;
        private final RuntimeException[] failureByItem;

        private MapRun(final List<T> items, final Function<T, R> call) {
            this.items = items;
            this.call = call;
            this.resultByItem = new Object[items.size()];
            this.failureByItem = new RuntimeException[items.size()];
        }

        // A worker records a call's runtime failure for its item and stops the run; an Error also
        // stops the run, and escapes the worker.
        @SuppressWarnings("PMD.AvoidCatchingGenericException")
        private void work() {
            int index = next.getAndIncrement();
            while (index < items.size() && !failed.get()) {
                boolean completed = false;
                try {
                    resultByItem[index] = call.apply(items.get(index));
                    completed = true;
                } catch (final RuntimeException failure) {
                    failureByItem[index] = failure;
                } finally {
                    if (!completed) {
                        failed.set(true);
                    }
                }
                index = next.getAndIncrement();
            }
        }

        @SuppressWarnings("unchecked")
        private List<R> results() {
            for (final RuntimeException failure : failureByItem) {
                if (failure != null) {
                    throw failure;
                }
            }
            final List<R> mapped = new ArrayList<>(resultByItem.length);
            Arrays.stream(resultByItem).forEach(result -> mapped.add((R) result));
            return mapped;
        }
    }
}

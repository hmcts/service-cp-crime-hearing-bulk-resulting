package uk.gov.hmcts.cp.bulkresulting.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class BoundedParallelTest {

    private static final Integer FAILING_ITEM = 2;
    private static final Integer ITEM_ONE = 1;
    private static final Integer ITEM_TWO = 2;
    private static final Integer ITEM_THREE = 3;

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void close() {
        executor.close();
    }

    @Test
    void map_should_keep_order_and_never_exceed_the_bound() {
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();
        final BoundedParallel parallel = new BoundedParallel(executor, 2);

        final List<Integer> results = parallel.map(List.of(1, 2, 3, 4, 5, 6), item -> {
            peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                Thread.sleep(20);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            inFlight.decrementAndGet();
            return item * 10;
        });

        assertThat(results).containsExactly(10, 20, 30, 40, 50, 60);
        assertThat(peak.get()).isLessThanOrEqualTo(2);
    }

    @Test
    void map_should_rethrow_the_failure_unchanged() {
        final BoundedParallel parallel = new BoundedParallel(executor, 3);

        assertThatThrownBy(() -> parallel.map(List.of(1, 2), item -> {
            if (FAILING_ITEM.equals(item)) {
                throw new InvalidFilterException("boom");
            }
            return item;
        })).isInstanceOf(InvalidFilterException.class).hasMessage("boom");
    }

    @Nested
    @DisplayName("Stopping on the first failure")
    class StopOnFailure {

        @Test
        void map_after_a_failure_should_skip_the_calls_not_yet_started() {
            final Set<Integer> called = ConcurrentHashMap.newKeySet();
            final BoundedParallel parallel = new BoundedParallel(executor, 1);

            assertThatThrownBy(() -> parallel.map(List.of(1, 2, 3, 4), item -> {
                called.add(item);
                if (ITEM_ONE.equals(item)) {
                    throw new InvalidFilterException("first");
                }
                return item;
            })).hasMessage("first");
            assertThat(called).containsExactly(1);
        }

        @Test
        void map_after_a_failure_should_wait_for_the_calls_under_way() {
            final CountDownLatch slowStarted = new CountDownLatch(1);
            final AtomicBoolean slowFinished = new AtomicBoolean();
            final BoundedParallel parallel = new BoundedParallel(executor, 2);

            assertThatThrownBy(() -> parallel.map(List.of(1, 2), item -> {
                if (ITEM_TWO.equals(item)) {
                    slowStarted.countDown();
                    pause(200);
                    slowFinished.set(true);
                    return item;
                }
                await(slowStarted);
                throw new InvalidFilterException("first");
            })).hasMessage("first");
            assertThat(slowFinished).isTrue();
        }

        @Test
        void map_with_two_failures_should_rethrow_the_earliest_item_s_not_the_first_to_finish() {
            final CountDownLatch laterFailed = new CountDownLatch(1);
            final CountDownLatch earlierStarted = new CountDownLatch(1);
            final BoundedParallel parallel = new BoundedParallel(executor, 3);

            assertThatThrownBy(() -> parallel.map(List.of(1, 2, 3), item -> {
                if (ITEM_ONE.equals(item)) {
                    earlierStarted.countDown();
                    await(laterFailed);
                    pause(50);
                    throw new InvalidFilterException("item 1");
                }
                if (ITEM_THREE.equals(item)) {
                    await(earlierStarted);
                    laterFailed.countDown();
                    throw new InvalidFilterException("item 3");
                }
                return item;
            })).hasMessage("item 1");
        }

        @Test
        void map_with_an_earlier_item_skipped_should_rethrow_the_failure_of_the_item_that_ran() {
            final AtomicInteger calls = new AtomicInteger();
            final BoundedParallel parallel = new BoundedParallel(executor, 1);

            assertThatThrownBy(() -> parallel.map(List.of(1, 2, 3), item -> {
                calls.incrementAndGet();
                throw new InvalidFilterException("item " + item);
            })).hasMessage("item 1");
            assertThat(calls).hasValue(1);
        }

        @Test
        void map_after_an_error_should_skip_the_calls_not_yet_started_and_rethrow_the_error_unwrapped() {
            final Set<Integer> called = ConcurrentHashMap.newKeySet();
            final LinkageError fatal = new LinkageError("fatal");
            // One thread runs the two workers one after the other, so the second starts after the error.
            try (ExecutorService oneThread = Executors.newSingleThreadExecutor()) {
                final BoundedParallel parallel = new BoundedParallel(oneThread, 2);

                assertThatThrownBy(() -> parallel.map(List.of(1, 2, 3, 4), item -> {
                    called.add(item);
                    if (ITEM_ONE.equals(item)) {
                        throw fatal;
                    }
                    return item;
                })).isSameAs(fatal);
            }
            assertThat(called).containsExactly(ITEM_ONE);
        }

        private static void await(final CountDownLatch latch) {
            try {
                assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }

        private static void pause(final long millis) {
            try {
                Thread.sleep(millis);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }
    }
}

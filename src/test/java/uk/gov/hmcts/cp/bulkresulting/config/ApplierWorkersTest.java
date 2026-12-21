package uk.gov.hmcts.cp.bulkresulting.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.jms.config.JmsListenerEndpointRegistry;

class ApplierWorkersTest {

    private static final Duration DRAIN = Duration.ofSeconds(5);
    private static final long PATIENCE_SECONDS = 5;

    @Test
    void a_task_should_run_on_a_worker_thread_not_the_callers() throws Exception {
        try (ApplierWorkers workers = new ApplierWorkers(2, 10, DRAIN)) {
            final AtomicReference<String> ranOn = new AtomicReference<>();
            final CountDownLatch done = new CountDownLatch(1);

            workers.execute(() -> {
                ranOn.set(Thread.currentThread().getName());
                done.countDown();
            });

            assertThat(done.await(PATIENCE_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(ranOn.get()).startsWith("outcome-applier-").isNotEqualTo(Thread.currentThread().getName());
        }
    }

    @Test
    void a_task_beyond_the_workers_and_the_queue_should_be_refused() throws Exception {
        try (ApplierWorkers workers = new ApplierWorkers(1, 1, DRAIN)) {
            final CountDownLatch started = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            workers.execute(() -> {
                started.countDown();
                awaitQuietly(release);
            });
            assertThat(started.await(PATIENCE_SECONDS, TimeUnit.SECONDS)).isTrue();
            workers.execute(() -> {});

            assertThatThrownBy(() -> workers.execute(() -> {})).isInstanceOf(RejectedExecutionException.class);
            release.countDown();
        }
    }

    @Test
    @SuppressWarnings("PMD.CloseResource") // the stop under test shuts the workers down
    void a_stop_should_wait_for_the_application_under_way_and_then_refuse_more() throws Exception {
        final ApplierWorkers workers = new ApplierWorkers(1, 10, DRAIN);
        workers.start();
        final CountDownLatch started = new CountDownLatch(1);
        final AtomicBoolean finished = new AtomicBoolean();
        workers.execute(() -> {
            started.countDown();
            sleepQuietly(Duration.ofMillis(300));
            finished.set(true);
        });
        assertThat(started.await(PATIENCE_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(workers.isRunning()).isTrue();

        workers.stop();

        assertThat(finished).isTrue();
        assertThat(workers.terminated()).isTrue();
        assertThat(workers.isRunning()).isFalse();
        assertThatThrownBy(() -> workers.execute(() -> {})).isInstanceOf(RejectedExecutionException.class);
    }

    @Test
    @SuppressWarnings("PMD.CloseResource") // the stop under test shuts the workers down
    void a_stop_should_interrupt_what_outlasts_the_drain() throws Exception {
        final ApplierWorkers workers = new ApplierWorkers(1, 10, Duration.ofMillis(100));
        workers.start();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);
        workers.execute(() -> {
            started.countDown();
            try {
                Thread.sleep(Duration.ofMinutes(1));
            } catch (final InterruptedException expected) {
                interrupted.countDown();
            }
        });
        assertThat(started.await(PATIENCE_SECONDS, TimeUnit.SECONDS)).isTrue();

        workers.stop();

        assertThat(interrupted.await(PATIENCE_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(workers.isRunning()).isFalse();
    }

    @Test
    void the_workers_should_stop_after_the_listener_registry() {
        try (ApplierWorkers workers = new ApplierWorkers(1, 1, DRAIN)) {
            assertThat(workers.getPhase()).isLessThan(new JmsListenerEndpointRegistry().getPhase());
        }
    }

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            latch.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleepQuietly(final Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}

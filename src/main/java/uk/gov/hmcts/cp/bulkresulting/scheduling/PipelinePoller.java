package uk.gov.hmcts.cp.bulkresulting.scheduling;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineWorker;
import uk.gov.hmcts.cp.bulkresulting.pipeline.TemplatePass;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DispatchGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PollGate;

/**
 * Polls for due rows when the poll gate (readiness) and then the dispatch gate are open: first the template pass (FR-026a), which needs
 * no slot and admits the batches whose template links hold, then the claim of at most one row per
 * worker from those batches and the rows already under way, and runs each claimed row once. A run that fails leaves its claim to expire; the row is claimed again after it.
 * Each poll that passed both gates is reported to the pipeline's hook with its duration.
 */
public class PipelinePoller {

    private static final Logger LOGGER = LoggerFactory.getLogger(PipelinePoller.class);

    private final PollGate pollGate;
    private final DispatchGate gate;
    private final HearingRows rows;
    private final TemplatePass templatePass;
    private final PipelineWorker worker;
    private final ExecutorService executor;
    private final int workers;
    private final PipelineObserver observer;
    private final String owner = "bulkresulting-" + UUID.randomUUID();

    /**
     * Creates the poller.
     *
     * @param pollGate     the readiness gate, checked before the dispatch gate
     * @param gate         the dispatch gate
     * @param rows         the row store
     * @param templatePass the template pass, first in each poll
     * @param worker       the worker
     * @param executor     runs each claimed row
     * @param workers      the most rows claimed per poll
     * @param observer     the pipeline's hook
     */
    public PipelinePoller(final PollGate pollGate, final DispatchGate gate, final HearingRows rows,
                          final TemplatePass templatePass, final PipelineWorker worker, final ExecutorService executor,
                          final int workers, final PipelineObserver observer) {
        this.pollGate = pollGate;
        this.gate = gate;
        this.rows = rows;
        this.templatePass = templatePass;
        this.worker = worker;
        this.executor = executor;
        this.workers = workers;
        this.observer = observer;
    }

    /**
     * One poll: the template pass, then claims and runs due rows, waiting for every run before the next poll. A failed run
     * does not stop the others; once all have finished the poll fails, naming how many failed, and
     * each failed row's claim expires so it is claimed again. The first poll comes one poll interval
     * after start, not while the context is still starting.
     */
    @Scheduled(initialDelayString = "${bulkresulting.pipeline.poll-interval}",
            fixedDelayString = "${bulkresulting.pipeline.poll-interval}")
    public void poll() {
        if (pollGate.open() && gate.open()) {
            final long started = System.nanoTime();
            try {
                claimAndRun();
            } finally {
                observer.pollEnded(Duration.ofNanos(System.nanoTime() - started));
            }
        }
    }

    @SuppressWarnings("PMD.AvoidInstantiatingObjectsInLoops")
    private void claimAndRun() {
        final Set<UUID> admitted = templatePass.run(workers);
        final List<PipelineRow> claimed = rows.claim(owner, workers, admitted);
        final List<Future<?>> runs = claimed.stream().<Future<?>>map(row -> executor.submit(() -> worker.run(row)))
                .toList();
        IllegalStateException failure = null;
        for (final Future<?> run : runs) {
            final Throwable failed = await(run);
            if (failed != null) {
                failure = failure == null ? new PipelineRunException(failed) : failure;
                failure.addSuppressed(failed);
            }
        }
        if (failure != null) {
            LOGGER.error("Pipeline poll: {} of {} runs failed; their claims will expire",
                    failure.getSuppressed().length, runs.size());
            throw failure;
        }
    }

    private static Throwable await(final Future<?> run) {
        Throwable failed = null;
        try {
            run.get();
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The pipeline poll was interrupted", interrupted);
        } catch (final ExecutionException runFailed) {
            failed = runFailed.getCause();
        }
        return failed;
    }

    /** A poll in which at least one run failed; every failure is suppressed on it. */
    /* default */ static final class PipelineRunException extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        /* default */ PipelineRunException(final Throwable first) {
            super("A pipeline run failed", first);
        }
    }
}

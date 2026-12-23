package uk.gov.hmcts.cp.bulkresulting.support;

import java.time.Clock;
import java.util.concurrent.ExecutorService;
import org.springframework.context.ApplicationContext;
import uk.gov.hmcts.cp.bulkresulting.config.PipelineProperties;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Backoff;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PermissionSweep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineWorker;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.TemplatePass;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.UnreachableUnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.WaitAgainExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.Batches;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DispatchGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingCommands;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PollGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ResultDefinitions;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;

/**
 * A poller wired as the service's own, from the context's beans and settings, but with 004's default
 * expired-wait pair ({@link WaitAgainExpiredWaitRule}, {@link UnreachableUnconfirmedMove}) in place of
 * 006's: for 004's cases that pin what 004's own rule does, now that 006's pair is the context's
 * (006 tasks.md, T027).
 */
public final class DefaultRulePoller {

    private DefaultRulePoller() {
    }

    /**
     * The poller.
     *
     * @param context the service's context
     * @return a poller whose worker has 004's default expired-wait pair
     */
    public static PipelinePoller of(final ApplicationContext context) {
        final PipelineProperties pipeline = context.getBean(PipelineProperties.class);
        final HearingRows rows = context.getBean(HearingRows.class);
        final PipelineObserver observer = context.getBean(PipelineObserver.class);
        final PipelineWorker worker = new PipelineWorker(rows, context.getBean(HearingCommands.class),
                context.getBean(Batches.class), context.getBean(ResultDefinitions.class), context.getBean(ReadStep.class),
                new PermissionSweep(rows), new WaitAgainExpiredWaitRule(), new UnreachableUnconfirmedMove(),
                new PipelineWorker.Settings(pipeline.eventWait(), pipeline.sendWindow(),
                        pipeline.connectTimeout().plus(pipeline.readTimeout()), pipeline.writeReserve(),
                        pipeline.idleLimit(), new Backoff(pipeline.backoffSteps(), pipeline.backoffRepeat(),
                        pipeline.backoffBudget())),
                observer, context.getBeanProvider(Clock.class).getIfAvailable(Clock::systemUTC));
        return new PipelinePoller(context.getBean(PollGate.class), context.getBean(DispatchGate.class), rows,
                new TemplatePass(rows), worker, context.getBean(ExecutorService.class), pipeline.workers(), observer);
    }
}

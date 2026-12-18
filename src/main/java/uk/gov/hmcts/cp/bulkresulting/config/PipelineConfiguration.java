package uk.gov.hmcts.cp.bulkresulting.config;

import java.util.concurrent.ExecutorService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcDraftOwners;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcHearingRows;
import uk.gov.hmcts.cp.bulkresulting.cp.HearingCommandClient;
import uk.gov.hmcts.cp.bulkresulting.cp.HearingReadClient;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Backoff;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineWorker;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DispatchGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DraftOwners;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingCommands;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingQueries;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;

/**
 * Wires the per-hearing pipeline (004, User Story 2 slice). 004's replaceable defaults are in
 * {@link PipelineDefaultsAutoConfiguration}, which runs after every configuration of the service.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class PipelineConfiguration {

    /**
     * The row store.
     *
     * @param jdbcClient         the JDBC client
     * @param transactionManager the transaction manager
     * @param pipeline           the pipeline settings
     * @param inflight           the in-flight cap
     * @return the store behind the rows port
     */
    @Bean
    public HearingRows hearingRows(final JdbcClient jdbcClient, final PlatformTransactionManager transactionManager,
                                   final PipelineProperties pipeline, final InflightProperties inflight) {
        return new JdbcHearingRows(jdbcClient, new TransactionTemplate(transactionManager),
                new JdbcHearingRows.Settings(pipeline.claim(), pipeline.processingDeadline(), pipeline.backoffBudget(),
                        pipeline.writeReserve(), pipeline.idleLimit(), inflight.maxHearings()));
    }

    /**
     * Hearing's commands, on their own client and timeouts.
     *
     * @param properties the service settings
     * @param pipeline   the pipeline settings
     * @return the client behind the commands port
     */
    @Bean
    public HearingCommands hearingCommands(final BulkResultingProperties properties, final PipelineProperties pipeline) {
        return new HearingCommandClient(properties.cp().baseUrl(), pipeline.connectTimeout(), pipeline.readTimeout());
    }

    /**
     * Hearing's queries for the read step, on their own client and the pipeline's timeouts, with no
     * retry.
     *
     * @param properties the service settings
     * @param pipeline   the pipeline settings
     * @return the client behind the queries port
     */
    @Bean
    public HearingQueries hearingQueries(final BulkResultingProperties properties, final PipelineProperties pipeline) {
        return new HearingReadClient(properties.cp().baseUrl(), pipeline.connectTimeout(), pipeline.readTimeout());
    }

    /**
     * The draft-ownership record.
     *
     * @param jdbcClient the JDBC client
     * @return the reader behind the port
     */
    @Bean
    public DraftOwners draftOwners(final JdbcClient jdbcClient) {
        return new JdbcDraftOwners(jdbcClient);
    }

    /**
     * The read step.
     *
     * @param queries     hearing's queries
     * @param draftOwners the draft-ownership record
     * @return the step
     */
    @Bean
    public ReadStep readStep(final HearingQueries queries, final DraftOwners draftOwners) {
        return new ReadStep(queries, draftOwners);
    }

    /**
     * The worker.
     *
     * @param rows     the row store
     * @param commands hearing's commands
     * @param readStep the read step
     * @param rule     the expired-wait rule
     * @param move     the move to UNCONFIRMED
     * @param pipeline the settings
     * @return the worker
     */
    @Bean
    public PipelineWorker pipelineWorker(final HearingRows rows, final HearingCommands commands,
                                         final ReadStep readStep, final ExpiredWaitRule rule,
                                         final UnconfirmedMove move, final PipelineProperties pipeline) {
        return new PipelineWorker(rows, commands, readStep, rule, move, new PipelineWorker.Settings(pipeline.eventWait(),
                pipeline.sendWindow(), new Backoff(pipeline.backoffSteps(), pipeline.backoffRepeat(),
                pipeline.backoffBudget())));
    }

    /**
     * The poller.
     *
     * @param gate     the dispatch gate
     * @param rows     the row store
     * @param worker   the worker
     * @param executor the executor runs go on
     * @param pipeline the settings
     * @return the poller
     */
    @Bean
    public PipelinePoller pipelinePoller(final DispatchGate gate, final HearingRows rows, final PipelineWorker worker,
                                         final ExecutorService executor, final PipelineProperties pipeline) {
        return new PipelinePoller(gate, rows, worker, executor, pipeline.workers());
    }
}

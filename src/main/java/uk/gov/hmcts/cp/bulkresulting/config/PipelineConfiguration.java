package uk.gov.hmcts.cp.bulkresulting.config;

import java.util.concurrent.ExecutorService;
import org.springframework.beans.factory.ObjectProvider;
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
import uk.gov.hmcts.cp.bulkresulting.cp.UsersGroupsPermissionsClient;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Backoff;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PermissionSweep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineWorker;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.TemplatePass;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.AccessRecheck;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DispatchGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DraftOwners;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingCommands;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingQueries;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.security.DroolsAccessRecheck;
import uk.gov.hmcts.cp.bulkresulting.security.SubmitterPermissions;
import uk.gov.moj.cpp.authz.drools.DroolsAuthzEngine;
import uk.gov.moj.cpp.authz.http.config.HttpAuthzProperties;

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
     * usersgroups' logged-in-user permissions for the access re-check, as the submitter, on their own
     * client and the pipeline's timeouts, with no retry.
     *
     * @param properties the service settings
     * @param pipeline   the pipeline settings
     * @return the client
     */
    @Bean
    public SubmitterPermissions submitterPermissions(final BulkResultingProperties properties,
                                                     final PipelineProperties pipeline) {
        return new UsersGroupsPermissionsClient(properties.cp().baseUrl(), pipeline.connectTimeout(),
                pipeline.readTimeout());
    }

    /**
     * The access re-check over the service's own Drools rules: the authorisation filter's engine when
     * the filter is on, otherwise an engine over the same rules ({@code classpath:/acl/**}{@code /*.drl}),
     * so the re-check never depends on the filter's switch (FR-018a).
     *
     * @param engine      the filter's engine, when there is one
     * @param permissions the submitter's permissions
     * @return the re-check
     */
    @Bean
    public AccessRecheck accessRecheck(final ObjectProvider<DroolsAuthzEngine> engine,
                                       final SubmitterPermissions permissions) {
        return new DroolsAccessRecheck(engine.getIfAvailable(PipelineConfiguration::serviceRules), permissions);
    }

    private static DroolsAuthzEngine serviceRules() {
        final HttpAuthzProperties rules = new HttpAuthzProperties();
        rules.setDroolsClasspathPattern("classpath:/acl/**/*.drl");
        return new DroolsAuthzEngine(rules);
    }

    /**
     * The read step.
     *
     * @param queries       hearing's queries
     * @param draftOwners   the draft-ownership record
     * @param accessRecheck the access re-check
     * @return the step
     */
    @Bean
    public ReadStep readStep(final HearingQueries queries, final DraftOwners draftOwners,
                             final AccessRecheck accessRecheck) {
        return new ReadStep(queries, draftOwners, accessRecheck);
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
        return new PipelineWorker(rows, commands, readStep, new PermissionSweep(rows), rule, move,
                new PipelineWorker.Settings(pipeline.eventWait(), pipeline.sendWindow(),
                        new Backoff(pipeline.backoffSteps(), pipeline.backoffRepeat(), pipeline.backoffBudget())));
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
        return new PipelinePoller(gate, rows, new TemplatePass(rows), worker, executor, pipeline.workers());
    }
}

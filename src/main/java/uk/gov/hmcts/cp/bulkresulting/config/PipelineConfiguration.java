package uk.gov.hmcts.cp.bulkresulting.config;

import com.github.benmanes.caffeine.cache.Ticker;
import java.time.Clock;
import java.util.concurrent.ExecutorService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcBatches;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcDraftOwners;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcHearingRows;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcInflightSlots;
import uk.gov.hmcts.cp.bulkresulting.cp.HearingCommandClient;
import uk.gov.hmcts.cp.bulkresulting.cp.HearingReadClient;
import uk.gov.hmcts.cp.bulkresulting.cp.NotepadDefinitionsClient;
import uk.gov.hmcts.cp.bulkresulting.cp.UsersGroupsPermissionsClient;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Backoff;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PermissionSweep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineWorker;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.TemplatePass;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.AccessRecheck;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.Batches;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DispatchGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DraftOwners;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingCommands;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingQueries;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.InflightSlots;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PollGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ResultDefinitions;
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
     * @param observer           the pipeline's hook
     * @param draftOwners        the draft-ownership record a resumed attempt's claim checks
     * @return the store behind the rows port
     */
    @Bean
    public HearingRows hearingRows(final JdbcClient jdbcClient, final PlatformTransactionManager transactionManager,
                                   final PipelineProperties pipeline, final InflightProperties inflight,
                                   final PipelineObserver observer, final DraftOwners draftOwners) {
        return new JdbcHearingRows(jdbcClient, new TransactionTemplate(transactionManager),
                new JdbcHearingRows.Settings(pipeline.claim(), pipeline.processingDeadline(), pipeline.backoffBudget(),
                        pipeline.writeReserve(), pipeline.idleLimit(), inflight.maxHearings()), observer, draftOwners);
    }

    /**
     * The in-flight slots.
     *
     * @param jdbcClient the JDBC client
     * @return the store behind the port
     */
    @Bean
    public InflightSlots inflightSlots(final JdbcClient jdbcClient) {
        return new JdbcInflightSlots(jdbcClient);
    }

    /**
     * At start-up, once every bean is made and before the first poll, the slots up to this instance's
     * cap are made sure of (plan.md, Slots): a raised cap has its new slots, a lowered one deletes none.
     *
     * @param slots    the in-flight slots
     * @param inflight the in-flight cap
     * @return the start-up step
     */
    @Bean
    public SmartInitializingSingleton inflightSlotsAtStartUp(final InflightSlots slots,
                                                             final InflightProperties inflight) {
        return () -> slots.ensure(inflight.maxHearings());
    }

    /**
     * Hearing's commands, on their own client and timeouts.
     *
     * @param properties the service settings
     * @param pipeline   the pipeline settings
     * @param observer   the call hook
     * @return the client behind the commands port
     */
    @Bean
    public HearingCommands hearingCommands(final BulkResultingProperties properties, final PipelineProperties pipeline,
                                           final CallObserver observer) {
        return new HearingCommandClient(properties.cp().baseUrl(), pipeline.connectTimeout(), pipeline.readTimeout(),
                observer);
    }

    /**
     * Hearing's queries for the read step, on their own client and the pipeline's timeouts, with no
     * retry.
     *
     * @param properties the service settings
     * @param pipeline   the pipeline settings
     * @param observer   the call hook
     * @return the client behind the queries port
     */
    @Bean
    public HearingQueries hearingQueries(final BulkResultingProperties properties, final PipelineProperties pipeline,
                                         final CallObserver observer) {
        return new HearingReadClient(properties.cp().baseUrl(), pipeline.connectTimeout(), pipeline.readTimeout(),
                observer);
    }

    /**
     * Reference data's notepad definitions for the save, as the submitter, on their own client and the
     * pipeline's timeouts, with no retry; each short code's answer is held for its batch for the back-off
     * budget, and the short codes not yet held are read at most the Common Platform parallelism at once.
     *
     * @param properties the service settings
     * @param pipeline   the pipeline settings
     * @param observer   the call hook
     * @param ticker     the time source of the hold: a bound Caffeine ticker (tests only), else the system's
     * @return the client behind the port
     */
    @Bean
    public ResultDefinitions resultDefinitions(final BulkResultingProperties properties,
                                               final PipelineProperties pipeline, final CallObserver observer,
                                               final ObjectProvider<Ticker> ticker) {
        return new NotepadDefinitionsClient(properties.cp().baseUrl(), pipeline.connectTimeout(),
                pipeline.readTimeout(), observer, pipeline.backoffBudget(), ticker.getIfAvailable(Ticker::systemTicker),
                properties.cp().parallelism());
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
     * The share's read of its batch.
     *
     * @param jdbcClient the JDBC client
     * @return the reader behind the port
     */
    @Bean
    public Batches batches(final JdbcClient jdbcClient) {
        return new JdbcBatches(jdbcClient);
    }

    /**
     * usersgroups' logged-in-user permissions for the access re-check, as the submitter, on their own
     * client and the pipeline's timeouts, with no retry.
     *
     * @param properties the service settings
     * @param pipeline   the pipeline settings
     * @param observer   the call hook
     * @return the client
     */
    @Bean
    public SubmitterPermissions submitterPermissions(final BulkResultingProperties properties,
                                                     final PipelineProperties pipeline, final CallObserver observer) {
        return new UsersGroupsPermissionsClient(properties.cp().baseUrl(), pipeline.connectTimeout(),
                pipeline.readTimeout(), observer);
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
     * @param batches  the share's read of its batch
     * @param definitions reference data's result definitions, for the save
     * @param readStep the read step
     * @param rule     the expired-wait rule
     * @param move     the move to UNCONFIRMED
     * @param pipeline the settings
     * @param observer the pipeline's hook
     * @param clock    a clock bean when one is given (a test's fixed clock), otherwise the system clock
     * @return the worker
     */
    @Bean
    @SuppressWarnings("checkstyle:ParameterNumber") // one bean wiring every port the worker needs
    public PipelineWorker pipelineWorker(final HearingRows rows, final HearingCommands commands, final Batches batches,
                                         final ResultDefinitions definitions, final ReadStep readStep, final ExpiredWaitRule rule,
                                         final UnconfirmedMove move, final PipelineProperties pipeline,
                                         final PipelineObserver observer, final ObjectProvider<Clock> clock) {
        return new PipelineWorker(rows, commands, batches, definitions, readStep, new PermissionSweep(rows), rule, move,
                new PipelineWorker.Settings(pipeline.eventWait(), pipeline.sendWindow(),
                        pipeline.connectTimeout().plus(pipeline.readTimeout()), pipeline.writeReserve(),
                        pipeline.idleLimit(), new Backoff(pipeline.backoffSteps(), pipeline.backoffRepeat(), pipeline.backoffBudget())),
                observer, clock.getIfAvailable(Clock::systemUTC));
    }

    /**
     * The poller.
     *
     * @param pollGate the readiness gate
     * @param gate     the dispatch gate
     * @param rows     the row store
     * @param worker   the worker
     * @param executor the executor runs go on
     * @param pipeline the settings
     * @param observer the pipeline's hook
     * @return the poller
     */
    @Bean
    @SuppressWarnings("checkstyle:ParameterNumber") // one bean wiring every port the poller needs
    public PipelinePoller pipelinePoller(final PollGate pollGate, final DispatchGate gate, final HearingRows rows,
                                         final PipelineWorker worker, final ExecutorService executor,
                                         final PipelineProperties pipeline, final PipelineObserver observer) {
        return new PipelinePoller(pollGate, gate, rows, new TemplatePass(rows), worker, executor, pipeline.workers(),
                observer);
    }
}

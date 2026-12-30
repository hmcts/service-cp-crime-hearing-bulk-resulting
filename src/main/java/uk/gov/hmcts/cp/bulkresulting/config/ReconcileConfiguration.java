package uk.gov.hmcts.cp.bulkresulting.config;

import java.util.Optional;
import java.util.function.Function;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.batch.RunFence;
import uk.gov.hmcts.cp.bulkresulting.cp.ReconcileHearingReader;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PollGate;
import uk.gov.hmcts.cp.bulkresulting.reconcile.HearingRecordReader;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileDecider;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLock;
import uk.gov.hmcts.cp.bulkresulting.scheduling.JdbcRunLock;
import uk.gov.hmcts.cp.bulkresulting.scheduling.ReconcileScheduler;

/**
 * 006's beans (006 tasks.md, T021 and T027): the start-up check of reconcile's settings, hearing's
 * record read as the submitter, the lease, the fence, the store, the decisions, one run and its firing;
 * and the beans behind 004's {@code ExpiredWaitRule} and {@code UnconfirmedMove} ports, so that 004's
 * defaults step aside together. The firing runs on reconcile's own one-thread task scheduler, through
 * the scheduling {@code PipelineConfiguration} enables. No setting turns reconcile off. The settings
 * check and the task scheduler are nested configurations of their own, so that each can be started
 * alone.
 */
@Configuration(proxyBeanMethods = false)
@Import({ReconcileConfiguration.Settings.class, ReconcileConfiguration.Scheduling.class})
public class ReconcileConfiguration {

    /** The name of reconcile's own task scheduler, which {@code ReconcileScheduler.fire} names. */
    public static final String RECONCILE_SCHEDULER = ReconcileScheduler.TASK_SCHEDULER;

    /** The host part of a lease's {@code locked_by} when the platform names none. */
    private static final String DEFAULT_HOST = "bulkresulting";

    /**
     * Hearing's share result and draft, read as the batch's submitter with reconcile's own timeouts.
     *
     * @param properties the service's settings, for the base URL
     * @param reconcile  006's settings
     * @param observer   the call hook
     * @return the reader
     */
    @Bean
    public HearingRecordReader reconcileHearingReader(final BulkResultingProperties properties,
                                                      final ReconcileProperties reconcile,
                                                      final CallObserver observer) {
        return new ReconcileHearingReader(properties.cp().baseUrl(), reconcile.connectTimeout(),
                reconcile.readTimeout(), observer);
    }

    /**
     * The run's lease on the database clock.
     *
     * @param jdbcClient the JDBC client
     * @param reconcile  006's settings
     * @return the lock
     */
    @Bean
    public RunLock reconcileRunLock(final JdbcClient jdbcClient, final ReconcileProperties reconcile) {
        final String host = Optional.ofNullable(System.getenv("HOSTNAME")).filter(name -> !name.isBlank())
                .orElse(DEFAULT_HOST);
        return new JdbcRunLock(jdbcClient, reconcile.lockAtMostFor(), reconcile.lockAtLeastFor(), reconcile.runMargin(),
                host, System::nanoTime);
    }

    /**
     * The fence around each of the run's changes.
     *
     * @param jdbcClient         the JDBC client
     * @param transactionManager the transaction manager
     * @return the fence
     */
    @Bean
    public RunFence reconcileRunFence(final JdbcClient jdbcClient, final PlatformTransactionManager transactionManager) {
        return new RunFence(jdbcClient, fenceTransactions(transactionManager), System::nanoTime);
    }

    /**
     * The transactions each fenced change runs in: always a new one ({@code PROPAGATION_REQUIRES_NEW}),
     * so a change never joins a transaction its caller has open; {@code Done} means committed, and the
     * cutoff is checked at the change's own commit. At {@code READ COMMITTED} whatever the data source's
     * default, so each statement after a row lock (a slot's holder and the active rows checked again under
     * the slot's lock) reads what committed before it.
     *
     * @param transactionManager the transaction manager
     * @return the template
     */
    public static TransactionTemplate fenceTransactions(final PlatformTransactionManager transactionManager) {
        final TransactionTemplate transactions = new TransactionTemplate(transactionManager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return transactions;
    }

    /**
     * The transaction the move to UNCONFIRMED opens: always a new one ({@code PROPAGATION_REQUIRES_NEW}),
     * at {@code READ COMMITTED}, as the fence's, so the move never joins a transaction its caller has
     * open: {@code true} means committed, and a lost move never marks its caller's transaction
     * rollback-only.
     *
     * @param transactionManager the transaction manager
     * @return the template
     */
    public static TransactionTemplate moveTransactions(final PlatformTransactionManager transactionManager) {
        final TransactionTemplate transactions = new TransactionTemplate(transactionManager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return transactions;
    }

    /**
     * 006's expired-wait rule behind 004's port, unconditionally: 004's default steps aside.
     *
     * @return the rule
     */
    @Bean
    public ReconcileExpiredWaitRule reconcileExpiredWaitRule() {
        return new ReconcileExpiredWaitRule();
    }

    /**
     * Reconcile's store over the batch tables, also 004's {@code UnconfirmedMove}, unconditionally: its
     * declared type names both ports, so 004's default move steps aside with 004's default rule.
     *
     * @param jdbcClient         the JDBC client
     * @param transactionManager the transaction manager
     * @param reconcile          006's settings
     * @param pipeline           004's settings, for the event wait, the idle limit and the write reserve
     * @param fence              the fence around each of the run's changes
     * @param pipelineObserver   004's hook, told of a batch roll-up
     * @param inflight           004's cap: a resume or save resend takes no slot numbered above it
     * @return the store
     */
    @Bean
    public JdbcReconcileStore reconcileStore(final JdbcClient jdbcClient, final PlatformTransactionManager transactionManager,
                                         final ReconcileProperties reconcile, final PipelineProperties pipeline,
                                         final RunFence fence, final PipelineObserver pipelineObserver,
                                         final InflightProperties inflight) {
        return new JdbcReconcileStore(jdbcClient, moveTransactions(transactionManager), reconcile.giveUpBudget(),
                pipeline.eventWait(), reconcile.verificationPeriod(), pipeline.idleLimit(), pipeline.writeReserve(), fence,
                pipelineObserver, inflight.maxHearings());
    }

    /**
     * The decisions.
     *
     * @return the decider
     */
    @Bean
    public ReconcileDecider reconcileDecider() {
        return new ReconcileDecider();
    }

    /**
     * One run.
     *
     * @param store     the store
     * @param reader    hearing's record
     * @param decider   the decisions
     * @param observer  the observation hook
     * @param validator the checked settings
     * @return the runner
     */
    @Bean
    public ReconcileRunner reconcileRunner(final ReconcileStore store, final HearingRecordReader reader,
                                           final ReconcileDecider decider, final ReconcileObserver observer,
                                           final ReconcileSettingsValidator validator) {
        return new ReconcileRunner(store, reader, decider, observer, validator.settings(), System::nanoTime,
                failureSqlState());
    }

    /**
     * The SQLSTATE a failure escaping a run carries, for the run line's {@code sqlState}: as the fence reads it.
     *
     * @return the classifier, answering null when the failure carries none
     */
    public static Function<Throwable, String> failureSqlState() {
        return RunFence::sqlState;
    }

    /**
     * The firing.
     *
     * @param lock     the lease
     * @param runner   one run
     * @param pollGate 004's poll gate
     * @return the scheduler
     */
    @Bean
    public ReconcileScheduler reconcileScheduler(final RunLock lock, final ReconcileRunner runner,
                                                 final PollGate pollGate) {
        return new ReconcileScheduler(lock, runner, pollGate);
    }

    /** Reconcile's own task scheduler, on its own. */
    @Configuration(proxyBeanMethods = false)
    public static class Scheduling {

        /**
         * Reconcile's task scheduler: one platform thread of its own, as 005's sweep scheduler. Not a
         * default candidate, so Spring Boot's scheduler stays in place for every other scheduled task (the
         * pipeline poller among them) and only reconcile's firing, naming it, runs here. Stopped with the
         * context: its closed event stops a run under way, waking a wait on a read still unanswered, and the
         * scheduler's stop waits for that run, which ends promptly, so its lease is released before the
         * connection pool closes.
         *
         * @return the scheduler
         */
        @Bean(name = RECONCILE_SCHEDULER, defaultCandidate = false)
        public ThreadPoolTaskScheduler reconcileTaskScheduler() {
            final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
            scheduler.setPoolSize(1);
            scheduler.setThreadNamePrefix("reconcile-");
            return scheduler;
        }
    }

    /** The start-up check of reconcile's settings, on its own. */
    @Configuration(proxyBeanMethods = false)
    public static class Settings {

        /**
         * The start-up check of reconcile's settings: the context refuses to start on an inconsistent one.
         *
         * @param reconcile 006's settings
         * @param pipeline  004's settings, for the event wait
         * @return the validator, already run
         */
        @Bean
        public ReconcileSettingsValidator reconcileSettingsValidator(final ReconcileProperties reconcile,
                                                                     final PipelineProperties pipeline) {
            return new ReconcileSettingsValidator(reconcile, pipeline);
        }
    }
}

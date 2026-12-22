package uk.gov.hmcts.cp.bulkresulting.config;

import jakarta.jms.ConnectionFactory;
import java.time.Clock;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.jms.ConnectionFactoryUnwrapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jms.annotation.EnableJms;
import org.springframework.jms.config.DefaultJmsListenerContainerFactory;
import org.springframework.jms.config.JmsListenerEndpointRegistry;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.batch.OutcomeRollup;
import uk.gov.hmcts.cp.bulkresulting.events.EventIntake;
import uk.gov.hmcts.cp.bulkresulting.events.EventSweep;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeEventApplier;
import uk.gov.hmcts.cp.bulkresulting.events.jms.HearingOutcomeListener;
import uk.gov.hmcts.cp.bulkresulting.events.jms.PublicEventsErrorHandler;
import uk.gov.hmcts.cp.bulkresulting.events.jms.SubscriptionOutcomeSource;
import uk.gov.hmcts.cp.bulkresulting.events.persistence.JdbcIntakeLookup;
import uk.gov.hmcts.cp.bulkresulting.events.persistence.JdbcKeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.persistence.JdbcOutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.TerminationPoints;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingQueries;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.OutcomeSource;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;

/**
 * Wires the outcome events (005) when {@code bulkresulting.events.enabled} is true: the subscription,
 * the intake, the applier and the sweep. With false nothing here exists and no broker connection is
 * attempted; 004's inactive outcome source stays in place.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "bulkresulting.events", name = "enabled", havingValue = "true")
@EnableJms
public class OutcomeEventsConfiguration {

    private static final String NATIVE = "native";

    /**
     * The bean name of the sweep's own scheduler. With virtual threads on, Boot's scheduler runs every
     * fixed-delay task on its one scheduler thread, one after another, so a sweep held in STATE "207"
     * reads would hold back 004's pipeline poller; the sweep is scheduled on this one instead.
     */
    public static final String SWEEP_SCHEDULER = "outcomeEventSweepScheduler";

    /** Added to one read's connect and read timeouts for the workers' drain at shutdown. */
    /* default */ static final Duration DRAIN_MARGIN = Duration.ofSeconds(10);

    /**
     * Refuses start-up when the events are enabled against a native broker without a broker URL, so
     * the service never falls back to a broker on localhost (005 data model: no default).
     *
     * @param environment the environment
     */
    public OutcomeEventsConfiguration(final Environment environment) {
        requireBrokerUrl(environment.getProperty("spring.artemis.mode", NATIVE),
                environment.getProperty("spring.artemis.broker-url"));
    }

    /**
     * The broker URL check.
     *
     * @param mode      {@code spring.artemis.mode}
     * @param brokerUrl {@code spring.artemis.broker-url}
     * @throws IllegalStateException naming the setting when the mode is native and the URL is blank
     */
    /* default */ static void requireBrokerUrl(final String mode, final String brokerUrl) {
        if (NATIVE.equalsIgnoreCase(mode) && (brokerUrl == null || brokerUrl.isBlank())) {
            throw new IllegalStateException("spring.artemis.broker-url (ARTEMIS_BROKER_URL) must be set when "
                    + "bulkresulting.events.enabled is true");
        }
    }

    /**
     * The listener container factory: topic, shared durable subscription with no client id,
     * transacted, one consumer per instance, the sanitised error handler. It takes Boot's Artemis
     * connection factory unwrapped from Boot's caching factory, as Boot's own listener factory does: a
     * listener container manages its own connection and sessions, and a cached session would outlive the
     * container's transactions.
     *
     * @param connectionFactory the broker connection, possibly Boot's caching factory
     * @return the factory
     */
    @Bean
    public DefaultJmsListenerContainerFactory publicEventsContainerFactory(final ConnectionFactory connectionFactory) {
        final DefaultJmsListenerContainerFactory factory = new DefaultJmsListenerContainerFactory();
        factory.setConnectionFactory(ConnectionFactoryUnwrapper.unwrapCaching(connectionFactory));
        factory.setPubSubDomain(true);
        factory.setSubscriptionDurable(true);
        factory.setSubscriptionShared(true);
        factory.setSessionTransacted(true);
        factory.setConcurrency("1");
        factory.setErrorHandler(new PublicEventsErrorHandler());
        return factory;
    }

    /**
     * The kept events.
     *
     * @param jdbcClient         the JDBC client
     * @param transactionManager the transaction manager
     * @param events             the settings
     * @param terminationPoints  told at the receipt's and the failure count's named points (no-op in production)
     * @return the store
     */
    @Bean
    public KeptEventStore keptEventStore(final JdbcClient jdbcClient, final PlatformTransactionManager transactionManager,
                                         final OutcomeEventsProperties events,
                                         final TerminationPoints terminationPoints) {
        return new JdbcKeptEventStore(jdbcClient, new TransactionTemplate(transactionManager), events.sweepInterval(),
                events.maxFailedApplications(), terminationPoints, events.transactionBounds());
    }

    /**
     * The applier.
     *
     * @param jdbcClient         the JDBC client
     * @param transactionManager the transaction manager
     * @param store              the kept events
     * @param events             the settings
     * @param observer           the telemetry hook
     * @param pipelineObserver   the pipeline's hook, told by 004's roll-up of a change to the batch
     * @param queries            004's hearing queries, as the submitter, for the STATE "207" read
     * @param pipeline           004's settings, whose timeouts the read claim must outlast
     * @param terminationPoints  told at an application's named points (no-op in production)
     * @return the applier
     */
    @Bean
    @SuppressWarnings("checkstyle:ParameterNumber") // one bean wiring every port the applier needs
    public OutcomeEventApplier outcomeEventApplier(final JdbcClient jdbcClient,
                                                   final PlatformTransactionManager transactionManager,
                                                   final KeptEventStore store, final OutcomeEventsProperties events,
                                                   final OutcomeEventObserver observer,
                                                   final PipelineObserver pipelineObserver,
                                                   final HearingQueries queries, final PipelineProperties pipeline,
                                                   final TerminationPoints terminationPoints) {
        requireReadClaim(events.readClaim(), pipeline.connectTimeout(), pipeline.readTimeout());
        return new OutcomeEventApplier(new JdbcOutcomeTransactions(jdbcClient, new TransactionTemplate(transactionManager),
                new JdbcOutcomeTransactions.Timings(events.sweepInterval(), events.readClaim(), events.transactionBounds()), observer,
                Clock.systemUTC(), new OutcomeRollup(jdbcClient, pipelineObserver), terminationPoints), store, observer,
                queries);
    }

    /**
     * The read claim check (005 data-model, Configuration): the claim must outlast one read.
     *
     * @param readClaim      {@code bulkresulting.events.read-claim}
     * @param connectTimeout 004's connect timeout
     * @param readTimeout    004's read timeout
     * @throws IllegalStateException naming the setting when the claim does not exceed both timeouts together
     */
    /* default */ static void requireReadClaim(final Duration readClaim, final Duration connectTimeout,
                                               final Duration readTimeout) {
        if (readClaim.compareTo(connectTimeout.plus(readTimeout)) <= 0) {
            throw new IllegalStateException("bulkresulting.events.read-claim (BULK_EVENTS_READ_CLAIM) must be greater "
                    + "than bulkresulting.pipeline.connect-timeout + bulkresulting.pipeline.read-timeout");
        }
    }

    /**
     * The applier's workers: {@code applier-parallelism} threads and a queue of {@code
     * applier-queue-capacity}. A stop drains for one hearing read's timeouts plus {@link #DRAIN_MARGIN}.
     *
     * @param events   the settings
     * @param pipeline 004's settings, whose timeouts bound the read an application may be making
     * @return the workers
     */
    @Bean
    public ApplierWorkers applierWorkers(final OutcomeEventsProperties events, final PipelineProperties pipeline) {
        return new ApplierWorkers(events.applierParallelism(), events.applierQueueCapacity(),
                pipeline.connectTimeout().plus(pipeline.readTimeout()).plus(DRAIN_MARGIN));
    }

    /**
     * The intake, handing each kept event to the applier's workers.
     *
     * @param jdbcClient the JDBC client
     * @param store      the kept events
     * @param applier    the applier
     * @param observer   the telemetry hook
     * @param workers    the applier's workers
     * @return the intake
     */
    @Bean
    public EventIntake eventIntake(final JdbcClient jdbcClient, final KeptEventStore store,
                                   final OutcomeEventApplier applier, final OutcomeEventObserver observer,
                                   final ApplierWorkers workers) {
        return new EventIntake(new JdbcIntakeLookup(jdbcClient), store, applier, observer, Clock.systemUTC(),
                workers::execute);
    }

    /**
     * The listener.
     *
     * @param intake            the intake
     * @param events            the settings
     * @param terminationPoints told before a message is acknowledged (no-op in production)
     * @return the listener
     */
    @Bean
    public HearingOutcomeListener hearingOutcomeListener(final EventIntake intake, final OutcomeEventsProperties events,
                                                         final TerminationPoints terminationPoints) {
        return new HearingOutcomeListener(intake, new HearingOutcomeListener.RedeliveryPause(events.redeliveryPauseCap()),
                terminationPoints);
    }

    /**
     * 005's outcome source, replacing 004's inactive default.
     *
     * @param registry the listener registry
     * @return the source
     */
    @Bean
    public OutcomeSource subscriptionOutcomeSource(final JmsListenerEndpointRegistry registry) {
        return new SubscriptionOutcomeSource(registry);
    }

    /**
     * The sweep's scheduler: one platform thread of its own. Not a default candidate, so Boot's scheduler
     * stays in place for every other scheduled task (the pipeline poller among them) and only the sweep,
     * naming it, runs here. Stopped with the context, interrupting a sweep under way, whose application
     * then leaves its event RECEIVED for the next sweep.
     *
     * @return the scheduler
     */
    @Bean(name = SWEEP_SCHEDULER, defaultCandidate = false)
    public ThreadPoolTaskScheduler outcomeEventSweepScheduler() {
        final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("outcome-sweep-");
        return scheduler;
    }

    /**
     * The sweep, scheduled every sweep interval on its own scheduler.
     *
     * @param store   the kept events
     * @param applier the applier
     * @param events  the settings
     * @return the scheduled sweep
     */
    @Bean
    public ScheduledSweep eventSweep(final KeptEventStore store, final OutcomeEventApplier applier,
                                     final OutcomeEventsProperties events) {
        return new ScheduledSweep(new EventSweep(store, applier, events.sweepBatchSize()));
    }

    /** Schedules the core's sweep. */
    public static class ScheduledSweep {

        private final EventSweep sweep;

        /* default */ ScheduledSweep(final EventSweep sweep) {
            this.sweep = sweep;
        }

        /** One sweep, on the sweep's own scheduler. */
        @Scheduled(fixedDelayString = "${bulkresulting.events.sweep-interval}", scheduler = SWEEP_SCHEDULER)
        public void run() {
            sweep.sweep();
        }
    }
}

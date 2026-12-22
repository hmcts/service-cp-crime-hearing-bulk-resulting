package uk.gov.hmcts.cp.bulkresulting.config;

import java.util.concurrent.ExecutorService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcBatchStore;
import uk.gov.hmcts.cp.bulkresulting.cp.CpHttpClient;
import uk.gov.hmcts.cp.bulkresulting.cp.HearingClient;
import uk.gov.hmcts.cp.bulkresulting.cp.ListingClient;
import uk.gov.hmcts.cp.bulkresulting.cp.NotepadDefinitionsClient;
import uk.gov.hmcts.cp.bulkresulting.cp.ReferenceDataClient;
import uk.gov.hmcts.cp.bulkresulting.cp.UsersGroupsProfileClient;
import uk.gov.hmcts.cp.bulkresulting.search.BoundedParallel;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchReads;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchSubmissionService;
import uk.gov.hmcts.cp.bulkresulting.submit.StoredBatchSubmissionService;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BatchRecords;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BatchStore;
import uk.gov.hmcts.cp.bulkresulting.submit.port.Hearings;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitObserver;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitterProfiles;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateChecker;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;
import uk.gov.hmcts.cp.bulkresulting.template.port.TemplateCheckRecorder;

/**
 * Wires the batch submit (003) from the bound {@code bulkresulting.*} settings. The submit's bulk
 * business types are 002's {@code BulkBusinessTypes} bean, with its shared 5-minute hold (FR-010).
 */
@Configuration(proxyBeanMethods = false)
public class SubmitConfiguration {

    /**
     * The template check mode in force, parsed at start-up and told once to the recorder, which logs
     * it; an unknown value stops start-up.
     *
     * @param properties the settings
     * @param recorder   the template check recorder, told the mode once
     * @return the mode
     */
    @Bean
    public TemplateValidationMode templateValidationMode(final BulkResultingProperties properties,
                                                         final TemplateCheckRecorder recorder) {
        final TemplateValidationMode mode = TemplateValidationMode.fromValue(properties.templateValidation().mode());
        recorder.modeInForce(mode);
        return mode;
    }

    /**
     * The submitter's profile, from usersgroups.
     *
     * @param http the Common Platform HTTP client
     * @return the usersgroups client behind the profiles port
     */
    @Bean
    public SubmitterProfiles submitterProfiles(final CpHttpClient http) {
        return new UsersGroupsProfileClient(http);
    }

    /**
     * The hearings, from hearing's {@code get.hearing}.
     *
     * @param http the Common Platform HTTP client
     * @return the hearing client behind the hearings port
     */
    @Bean
    public Hearings submitHearings(final CpHttpClient http) {
        return new HearingClient(http);
    }

    /**
     * The submit's Common Platform reads. The court centre's OU code and the listed hearings are read
     * by instances of their own, so no other port's bean is matched by their types.
     *
     * @param http          the Common Platform HTTP client
     * @param profiles      the submitter's profile
     * @param hearings      the hearings
     * @param businessTypes 002's bulk business types, with its shared 5-minute hold
     * @return the reads, grouped
     */
    @Bean
    public StoredBatchSubmissionService.Reads submitReads(final CpHttpClient http, final SubmitterProfiles profiles,
                                                          final Hearings hearings,
                                                          final BulkBusinessTypes businessTypes) {
        return new StoredBatchSubmissionService.Reads(profiles, new ReferenceDataClient(http), hearings, businessTypes,
                new ListingClient(http));
    }

    /**
     * The template checks (FR-012 to FR-018), reading reference data's result definitions and notepad
     * definitions as the submitter, the notepad reads bounded as the other parallel reads are.
     *
     * @param http       the Common Platform HTTP client
     * @param executor   the executor for parallel reads
     * @param recorder   where {@code log-only} differences go
     * @param properties the settings
     * @return the checker
     */
    @Bean
    public TemplateChecker templateChecker(final CpHttpClient http, final ExecutorService executor,
                                           final TemplateCheckRecorder recorder,
                                           final BulkResultingProperties properties) {
        return new TemplateChecker(new ReferenceDataClient(http), new NotepadDefinitionsClient(http), recorder,
                new BoundedParallel(executor, properties.cp().parallelism()));
    }

    /**
     * The batch store: its submit side ({@link BatchStore}) and its support reads ({@link BatchRecords}).
     *
     * @param jdbcClient         the JDBC client
     * @param transactionManager the transaction manager the take runs under
     * @param properties         the settings
     * @return the JDBC store behind the batch store and batch records ports
     */
    @Bean
    public JdbcBatchStore batchStore(final JdbcClient jdbcClient, final PlatformTransactionManager transactionManager,
                                     final BulkResultingProperties properties) {
        final BulkResultingProperties.Take take = properties.submit().take();
        final BulkResultingProperties.Reads reads = properties.submit().reads();
        return new JdbcBatchStore(jdbcClient, new TransactionTemplate(transactionManager),
                new JdbcBatchStore.Timeouts(take.lockTimeout(), take.statementTimeout(), take.idleTimeout()),
                new JdbcBatchStore.ReadTimeouts(reads.statementTimeout(), reads.idleTimeout()));
    }

    /**
     * The support reads (003 FR-026 to FR-028), over the batch store alone, whether or not the submit
     * takes hearings.
     *
     * @param records the batch store's reads
     * @return the reads
     */
    @Bean
    public BatchReads batchReads(final BatchRecords records) {
        return new BatchReads(records);
    }

    /**
     * The batch submit that takes hearings, only when {@code bulkresulting.submit.enabled} is true.
     *
     * @param reads      the Common Platform reads
     * @param store      the batch store
     * @param templates  the template checks
     * @param executor   the executor for parallel reads
     * @param mode       the template check mode in force
     * @param properties the settings
     * @param observer   told once how each submit ended
     * @return the service
     */
    @Bean
    @ConditionalOnProperty(prefix = "bulkresulting.submit", name = "enabled", havingValue = "true")
    public BatchSubmissionService batchSubmissionService(final StoredBatchSubmissionService.Reads reads,
                                                         final BatchStore store, final TemplateChecker templates,
                                                         final ExecutorService executor,
                                                         final TemplateValidationMode mode,
                                                         final BulkResultingProperties properties,
                                                         final SubmitObserver observer) {
        return new StoredBatchSubmissionService(reads, store, templates,
                new BoundedParallel(executor, properties.cp().parallelism()),
                new StoredBatchSubmissionService.Settings(properties.search().maxBatchSize(), mode), observer);
    }
}

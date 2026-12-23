package uk.gov.hmcts.cp.bulkresulting.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import uk.gov.hmcts.cp.bulkresulting.batch.BatchStateRepository;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcBulkDraftVersions;
import uk.gov.hmcts.cp.bulkresulting.cp.CpHttpClient;
import uk.gov.hmcts.cp.bulkresulting.cp.HearingDraftClient;
import uk.gov.hmcts.cp.bulkresulting.cp.HearingQueryClient;
import uk.gov.hmcts.cp.bulkresulting.cp.ListingClient;
import uk.gov.hmcts.cp.bulkresulting.cp.ProgressionClient;
import uk.gov.hmcts.cp.bulkresulting.cp.ReferenceDataBulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.cp.ReferenceDataClient;
import uk.gov.hmcts.cp.bulkresulting.search.BoundedParallel;
import uk.gov.hmcts.cp.bulkresulting.search.CandidateHearing;
import uk.gov.hmcts.cp.bulkresulting.search.HearingSearchService;
import uk.gov.hmcts.cp.bulkresulting.search.SearchFilterFactory;
import uk.gov.hmcts.cp.bulkresulting.search.port.AccountNumbers;
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchState;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.search.port.CandidateSource;
import uk.gov.hmcts.cp.bulkresulting.search.port.Court;
import uk.gov.hmcts.cp.bulkresulting.search.port.Courts;
import uk.gov.hmcts.cp.bulkresulting.search.port.HearingDrafts;
import uk.gov.hmcts.cp.bulkresulting.search.port.ShareStates;
import uk.gov.hmcts.cp.bulkresulting.web.CallerIdentityInterceptor;

/** Wires the search from the bound {@code bulkresulting.*} settings. */
@Configuration(proxyBeanMethods = false)
public class ServiceConfiguration {

    /**
     * The Common Platform HTTP client.
     *
     * @param properties the settings
     * @return the client
     */
    @Bean
    public CpHttpClient cpHttpClient(final BulkResultingProperties properties) {
        final BulkResultingProperties.Cp cp = properties.cp();
        return new CpHttpClient(cp.baseUrl(), cp.connectTimeout(), cp.readTimeout(), cp.maxAttempts(),
                cp.initialBackoff(), cp.maxBackoff(), wait -> Thread.sleep(wait.toMillis()));
    }

    /**
     * The executor the parallel dependency calls run on.
     *
     * @return a virtual-thread executor
     */
    @Bean(destroyMethod = "close")
    public ExecutorService dependencyCallExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    /**
     * Registers the caller identity check, which runs before parameter binding and validation, for
     * the endpoints that act as the user.
     *
     * @return the web configuration
     */
    @Bean
    public WebMvcConfigurer callerIdentity() {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(final InterceptorRegistry registry) {
                registry.addInterceptor(new CallerIdentityInterceptor())
                        .addPathPatterns("/hearings", "/batches", "/batches/*");
            }
        };
    }

    /**
     * The batch store reads, with bulk's own draft versions read from the ownership record
     * ({@code bulk_draft_owner}) inside the snapshot.
     *
     * @param jdbcClient         the JDBC client
     * @param transactionManager the transaction manager the snapshot runs under
     * @return the repository behind the batch state port
     */
    @Bean
    public BatchState batchState(final JdbcClient jdbcClient, final PlatformTransactionManager transactionManager) {
        return new BatchStateRepository(jdbcClient, new TransactionTemplate(transactionManager),
                new JdbcBulkDraftVersions(jdbcClient));
    }

    /**
     * The court centre for an OU code, from reference data.
     *
     * @param http the Common Platform HTTP client
     * @return the reference data client behind the courts port
     */
    @Bean
    public Courts courts(final CpHttpClient http) {
        return new ReferenceDataClient(http);
    }

    /**
     * The candidate hearings, from listing's range search.
     *
     * @param http the Common Platform HTTP client
     * @return the listing client behind the candidate source port
     */
    @Bean
    public CandidateSource candidateSource(final CpHttpClient http) {
        return new ListingClient(http);
    }

    /**
     * The share state, from hearing.
     *
     * @param http the Common Platform HTTP client
     * @return the hearing client behind the share states port
     */
    @Bean
    public ShareStates shareStates(final CpHttpClient http) {
        return new HearingQueryClient(http);
    }

    /**
     * The account numbers, from progression.
     *
     * @param http the Common Platform HTTP client
     * @return the progression client behind the account numbers port
     */
    @Bean
    public AccountNumbers accountNumbers(final CpHttpClient http) {
        return new ProgressionClient(http);
    }

    /**
     * The draft results, from hearing, read fresh on every search.
     *
     * @param http the Common Platform HTTP client
     * @return the hearing draft client behind the hearing drafts port
     */
    @Bean
    public HearingDrafts hearingDrafts(final CpHttpClient http) {
        return new HearingDraftClient(http);
    }

    /**
     * The bulk business types: the rota business types reference data marks as bulk resulting, held
     * for 5 minutes in one entry shared by every user.
     *
     * @param http   the Common Platform HTTP client
     * @param ticker the time source of the hold: a bound Caffeine ticker (tests only), else the system's
     * @return the reference data adapter behind the bulk business types port
     */
    @Bean
    public BulkBusinessTypes bulkBusinessTypes(final CpHttpClient http, final ObjectProvider<Ticker> ticker) {
        return new ReferenceDataBulkBusinessTypes(http, ticker.getIfAvailable(Ticker::systemTicker));
    }

    /**
     * The filter factory.
     *
     * @return the factory
     */
    @Bean
    public SearchFilterFactory searchFilterFactory() {
        return new SearchFilterFactory();
    }

    /**
     * The Common Platform reads the search uses.
     *
     * @param courts          the court centre for an OU code
     * @param candidateSource the candidate hearings
     * @param shareStates     the share state
     * @param accountNumbers  the account numbers
     * @param businessTypes   the bulk business types
     * @param drafts          the draft results
     * @return the reads, grouped
     */
    @Bean
    public HearingSearchService.Clients searchClients(final Courts courts, final CandidateSource candidateSource,
                                                      final ShareStates shareStates,
                                                      final AccountNumbers accountNumbers,
                                                      final BulkBusinessTypes businessTypes,
                                                      final HearingDrafts drafts) {
        return new HearingSearchService.Clients(courts, candidateSource, shareStates, accountNumbers,
                businessTypes, drafts);
    }

    /**
     * The hearing search.
     *
     * @param clients    the Common Platform reads, each behind its port
     * @param batchState the batch store reads
     * @param executor   the executor for parallel calls
     * @param properties the settings
     * @return the service
     */
    @Bean
    public HearingSearchService hearingSearchService(final HearingSearchService.Clients clients,
                                                     final BatchState batchState,
                                                     final ExecutorService executor,
                                                     final BulkResultingProperties properties) {
        final BulkResultingProperties.Search search = properties.search();
        final Cache<HearingSearchService.CandidateKey, List<CandidateHearing>> candidates = Caffeine.newBuilder()
                .expireAfterWrite(search.candidateCacheTtl())
                .maximumSize(search.candidateCacheMaxEntries())
                .build();
        final Cache<String, Court> courts = Caffeine.newBuilder()
                .expireAfterWrite(search.courtCacheTtl())
                .maximumSize(search.candidateCacheMaxEntries())
                .build();
        return new HearingSearchService(clients, batchState,
                new BoundedParallel(executor, properties.cp().parallelism()), candidates, courts,
                new HearingSearchService.Limits(search.listingMaxResults()));
    }
}

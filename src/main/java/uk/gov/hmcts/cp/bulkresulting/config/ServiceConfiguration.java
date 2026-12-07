package uk.gov.hmcts.cp.bulkresulting.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import uk.gov.hmcts.cp.bulkresulting.batch.BatchStateRepository;
import uk.gov.hmcts.cp.bulkresulting.cp.CpHttpClient;
import uk.gov.hmcts.cp.bulkresulting.cp.HearingQueryClient;
import uk.gov.hmcts.cp.bulkresulting.cp.ListingClient;
import uk.gov.hmcts.cp.bulkresulting.cp.ProgressionClient;
import uk.gov.hmcts.cp.bulkresulting.cp.ReferenceDataClient;
import uk.gov.hmcts.cp.bulkresulting.search.BoundedParallel;
import uk.gov.hmcts.cp.bulkresulting.search.CandidateHearing;
import uk.gov.hmcts.cp.bulkresulting.search.HearingSearchService;
import uk.gov.hmcts.cp.bulkresulting.search.SearchFilterFactory;
import uk.gov.hmcts.cp.bulkresulting.search.port.AccountNumbers;
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchState;
import uk.gov.hmcts.cp.bulkresulting.search.port.CandidateSource;
import uk.gov.hmcts.cp.bulkresulting.search.port.Court;
import uk.gov.hmcts.cp.bulkresulting.search.port.Courts;
import uk.gov.hmcts.cp.bulkresulting.search.port.ShareStates;

/** Wires the search from the bound {@code bulkresulting.*} settings. */
@Configuration(proxyBeanMethods = false)
public class ServiceConfiguration {

    /**
     * The clock that decides what today is.
     *
     * @param properties the settings
     * @return the clock
     */
    @Bean
    public Clock clock(final BulkResultingProperties properties) {
        return Clock.system(properties.search().timeZone());
    }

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
     * The batch store reads.
     *
     * @param jdbcClient the JDBC client
     * @return the repository behind the batch state port
     */
    @Bean
    public BatchState batchState(final JdbcClient jdbcClient) {
        return new BatchStateRepository(jdbcClient);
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
     * The filter factory.
     *
     * @param clock      the clock
     * @param properties the settings
     * @return the factory
     */
    @Bean
    public SearchFilterFactory searchFilterFactory(final Clock clock, final BulkResultingProperties properties) {
        return new SearchFilterFactory(clock, properties.search().searchWindowDays());
    }

    /**
     * The Common Platform reads the search uses.
     *
     * @param courts          the court centre for an OU code
     * @param candidateSource the candidate hearings
     * @param shareStates     the share state
     * @param accountNumbers  the account numbers
     * @return the reads, grouped
     */
    @Bean
    public HearingSearchService.Clients searchClients(final Courts courts, final CandidateSource candidateSource,
                                                      final ShareStates shareStates,
                                                      final AccountNumbers accountNumbers) {
        return new HearingSearchService.Clients(courts, candidateSource, shareStates, accountNumbers);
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
                new HearingSearchService.Limits(search.listingMaxResults(), search.pageSize()));
    }
}

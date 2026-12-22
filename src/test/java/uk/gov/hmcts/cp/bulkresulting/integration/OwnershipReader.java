package uk.gov.hmcts.cp.bulkresulting.integration;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.batch.BatchStateRepository;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcBulkDraftVersions;
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchState;

/**
 * Binds the search's batch state with the ownership reader over {@code bulk_draft_owner} in the test
 * context only (phase 7a). Production keeps {@code NoBulkDraftVersions} until phase 7b.
 */
@TestConfiguration(proxyBeanMethods = false)
public class OwnershipReader {

    /**
     * The batch store reads, with bulk's own draft versions read from the ownership record.
     *
     * @param jdbcClient         the JDBC client
     * @param transactionManager the transaction manager the snapshot runs under
     * @return the batch state the search uses in this context
     */
    @Bean
    @Primary
    public BatchState batchStateWithTheOwnershipReader(final JdbcClient jdbcClient,
                                                       final PlatformTransactionManager transactionManager) {
        return new BatchStateRepository(jdbcClient, new TransactionTemplate(transactionManager),
                new JdbcBulkDraftVersions(jdbcClient));
    }
}

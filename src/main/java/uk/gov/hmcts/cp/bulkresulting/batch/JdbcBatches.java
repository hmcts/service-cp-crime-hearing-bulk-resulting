package uk.gov.hmcts.cp.bulkresulting.batch;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareBatch;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.Batches;

/** The share's read of its batch over {@code bulk_resulting}: the stored template and the clerk profile. */
public class JdbcBatches implements Batches {

    private final JdbcClient jdbcClient;

    /**
     * Creates the reader.
     *
     * @param jdbcClient the JDBC client
     */
    public JdbcBatches(final JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    public ShareBatch shareBatch(final UUID bulkId) {
        throw new UnsupportedOperationException("The share's batch read is not built yet: " + jdbcClient);
    }
}

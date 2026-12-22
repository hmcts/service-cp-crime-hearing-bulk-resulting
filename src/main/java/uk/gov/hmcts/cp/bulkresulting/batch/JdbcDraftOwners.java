package uk.gov.hmcts.cp.bulkresulting.batch;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DraftOwners;

/** The draft-ownership record over {@code bulk_draft_owner} (V3). */
public class JdbcDraftOwners implements DraftOwners {

    private final JdbcClient jdbcClient;

    /**
     * Creates the reader.
     *
     * @param jdbcClient the JDBC client
     */
    public JdbcDraftOwners(final JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    public Optional<Integer> versionWritten(final UUID hearingId, final LocalDate day) {
        return jdbcClient.sql("""
                        SELECT version_written FROM bulk_draft_owner
                        WHERE hearing_id = :hearingId AND hearing_day = :day""")
                .param("hearingId", hearingId)
                .param("day", day)
                .query(Integer.class)
                .optional();
    }

    @Override
    public boolean namesBatchAt(final UUID hearingId, final LocalDate day, final UUID bulkId, final int version) {
        return jdbcClient.sql("""
                        SELECT bulk_id = :bulkId AND version_written = :version FROM bulk_draft_owner
                        WHERE hearing_id = :hearingId AND hearing_day = :day
                        FOR SHARE""")
                .param("bulkId", bulkId)
                .param("version", version)
                .param("hearingId", hearingId)
                .param("day", day)
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }
}

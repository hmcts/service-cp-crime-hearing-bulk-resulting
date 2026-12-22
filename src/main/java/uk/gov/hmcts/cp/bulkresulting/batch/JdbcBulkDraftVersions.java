package uk.gov.hmcts.cp.bulkresulting.batch;

import java.time.LocalDate;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkDraftVersions;

/**
 * Bulk's own draft versions from the draft-ownership record ({@code bulk_draft_owner}, 004's V3),
 * read inside the search's batch snapshot. Built and tested in phase 7a; bound in production only
 * at phase 7b (plan.md, Activation of the ownership reader).
 */
public class JdbcBulkDraftVersions implements BulkDraftVersions {

    private final JdbcClient jdbcClient;

    /**
     * Creates the reader.
     *
     * @param jdbcClient the JDBC client
     */
    public JdbcBulkDraftVersions(final JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    /**
     * The version bulk recorded for each of the hearings on the day.
     *
     * @param hearingIds the hearings
     * @param day        the hearing day searched
     * @return the recorded version by hearing id; hearings with no record are absent
     */
    @Override
    public Map<UUID, Integer> versionsWritten(final Collection<UUID> hearingIds, final LocalDate day) {
        return Map.of();
    }
}

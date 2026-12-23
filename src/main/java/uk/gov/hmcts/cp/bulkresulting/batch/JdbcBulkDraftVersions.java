package uk.gov.hmcts.cp.bulkresulting.batch;

import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkDraftVersions;

/**
 * Bulk's own draft versions from the draft-ownership record ({@code bulk_draft_owner}, 004's V3),
 * read inside the search's batch snapshot: it runs on the snapshot's connection, so it sees the same
 * committed state as the rest of the snapshot. A hearing with no record for the searched day is
 * absent, so its draft hides it (fail closed). The record is written only by 005, on hearing's
 * correlated draft-saved for a save bulk sent (plan.md, Ownership record and its writers).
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
        final Map<UUID, Integer> result = new HashMap<>();
        if (!hearingIds.isEmpty()) {
            jdbcClient.sql("""
                            SELECT hearing_id, version_written FROM bulk_draft_owner
                            WHERE hearing_day = :hearingDate AND hearing_id IN (:hearingIds)
                            """)
                    .param("hearingDate", day)
                    .param("hearingIds", hearingIds)
                    .query((resultSet, rowNumber) -> Map.entry(resultSet.getObject("hearing_id", UUID.class),
                            resultSet.getInt("version_written")))
                    .list()
                    .forEach(entry -> result.put(entry.getKey(), entry.getValue()));
        }
        return result;
    }
}

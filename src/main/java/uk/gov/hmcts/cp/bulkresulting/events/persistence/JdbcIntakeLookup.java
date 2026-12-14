package uk.gov.hmcts.cp.bulkresulting.events.persistence;

import java.time.LocalDate;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import uk.gov.hmcts.cp.bulkresulting.events.port.IntakeLookup;

/** The intake's one read: the hearing row's key, joined to its batch's status and date. */
public class JdbcIntakeLookup implements IntakeLookup {

    private final JdbcClient jdbcClient;

    /**
     * Creates the lookup.
     *
     * @param jdbcClient the JDBC client
     */
    public JdbcIntakeLookup(final JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    public boolean keeps(final UUID bulkId, final UUID hearingId, final LocalDate hearingDay) {
        return jdbcClient.sql("""
                        SELECT EXISTS (SELECT 1 FROM bulk_resulting_hearing h
                                       JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                                       WHERE h.bulk_id = :bulkId AND h.hearing_id = :hearingId
                                         AND b.status <> 'REFUSED' AND b.hearing_date = :hearingDay)""")
                .param("bulkId", bulkId)
                .param("hearingId", hearingId)
                .param("hearingDay", hearingDay)
                .query(Boolean.class)
                .single();
    }
}

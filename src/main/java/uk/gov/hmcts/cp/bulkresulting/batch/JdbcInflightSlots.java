package uk.gov.hmcts.cp.bulkresulting.batch;

import org.springframework.jdbc.core.simple.JdbcClient;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.InflightSlots;

/**
 * The in-flight slots over {@code bulk_inflight}: {@code token_id} is the slot number (004 plan.md,
 * Slots; data-model.md, V3).
 */
public class JdbcInflightSlots implements InflightSlots {

    private final JdbcClient jdbcClient;

    /**
     * Creates the slots' store.
     *
     * @param jdbcClient the JDBC client
     */
    public JdbcInflightSlots(final JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    public int ensure(final int maxHearings) {
        return jdbcClient.sql("""
                        INSERT INTO bulk_inflight (token_id)
                        SELECT CAST(slot AS smallint) FROM generate_series(1, :max) AS slot
                        ON CONFLICT (token_id) DO NOTHING""")
                .param("max", maxHearings)
                .update();
    }
}

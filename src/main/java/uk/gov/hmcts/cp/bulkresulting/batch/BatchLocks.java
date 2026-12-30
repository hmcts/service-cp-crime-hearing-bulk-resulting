package uk.gov.hmcts.cp.bulkresulting.batch;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The two locks every final move takes, in 004's order, before its compare-and-set: the batch
 * {@code FOR UPDATE}, then the row's slot {@code FOR UPDATE} if it holds one. Kept in one place for
 * 004's worker and 005's outcome events. 006's changes then lock the row itself, last, before they read
 * their decision time.
 */
final class BatchLocks {

    private BatchLocks() {
    }

    /**
     * Locks the batch.
     *
     * @param jdbcClient the JDBC client, in the caller's transaction
     * @param bulkId     the batch
     */
    /* default */ static void lockBatch(final JdbcClient jdbcClient, final UUID bulkId) {
        jdbcClient.sql("SELECT bulk_id FROM bulk_resulting WHERE bulk_id = :bulkId FOR UPDATE")
                .param("bulkId", bulkId).query(UUID.class).single();
    }

    /**
     * Locks the row's slot, after the batch.
     *
     * @param jdbcClient the JDBC client, in the caller's transaction
     * @param bulkId     the batch
     * @param hearingId  the hearing
     * @return whether the row holds a slot, now locked
     */
    /* default */ static boolean lockSlot(final JdbcClient jdbcClient, final UUID bulkId, final UUID hearingId) {
        return jdbcClient.sql("""
                        SELECT token_id FROM bulk_inflight
                        WHERE bulk_id = :bulkId AND hearing_id = :hearingId FOR UPDATE""")
                .param("bulkId", bulkId).param("hearingId", hearingId).query(Integer.class).optional().isPresent();
    }

    /**
     * Locks the hearing row, after the batch and the slot where they are locked, so that a time read by the
     * next statement is read after any wait on the row (006 data-model.md, Timing).
     *
     * @param jdbcClient the JDBC client, in the caller's transaction
     * @param bulkId     the batch
     * @param hearingId  the hearing
     */
    /* default */ static void lockRow(final JdbcClient jdbcClient, final UUID bulkId, final UUID hearingId) {
        jdbcClient.sql("""
                        SELECT 1 FROM bulk_resulting_hearing
                        WHERE bulk_id = :bulkId AND hearing_id = :hearingId FOR UPDATE""")
                .param("bulkId", bulkId).param("hearingId", hearingId).query(Integer.class).optional();
    }
}

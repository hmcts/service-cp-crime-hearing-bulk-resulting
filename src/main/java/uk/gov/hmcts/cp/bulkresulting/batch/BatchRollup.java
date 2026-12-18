package uk.gov.hmcts.cp.bulkresulting.batch;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The slot release and batch roll-up every final move makes in its own transaction (004 FR-012,
 * FR-014), after it has locked the batch, then the slot, and made its compare-and-set.
 */
final class BatchRollup {

    private static final int ONE_ROW = 1;

    /** For a transaction bounded once at its start, not before each statement: checks nothing. */
    /* default */ static final Runnable UNBOUNDED = () -> {};

    private BatchRollup() {
    }

    /**
     * Frees the row's slot and recomputes the batch's counts and, once no row is open, its status.
     *
     * @param jdbcClient the JDBC client, in the caller's transaction
     * @param bulkId     the batch
     * @param hearingId  the hearing
     * @param heldSlot   whether the caller found, and locked, a slot held by the row
     * @param bound      run before each statement: the caller's transaction bounds
     * @throws IllegalStateException when the release changed other than the one slot held, so that the
     *                               whole transaction rolls back (004 data model, slot writes)
     */
    /* default */ static void freeSlotAndRollUp(final JdbcClient jdbcClient, final UUID bulkId, final UUID hearingId,
                                                 final boolean heldSlot, final Runnable bound) {
        freeSlot(jdbcClient, bulkId, hearingId, heldSlot, bound);
        rollUp(jdbcClient, bulkId, bound);
    }

    /**
     * Frees the row's slot only; a caller that moves several rows in one transaction frees each and
     * then rolls the batch up once with {@link #rollUp}.
     *
     * @param jdbcClient the JDBC client, in the caller's transaction
     * @param bulkId     the batch
     * @param hearingId  the hearing
     * @param heldSlot   whether the caller found, and locked, a slot held by the row
     * @param bound      run before the statement: the caller's transaction bounds
     * @throws IllegalStateException when the release changed other than the one slot held
     */
    /* default */ static void freeSlot(final JdbcClient jdbcClient, final UUID bulkId, final UUID hearingId,
                                        final boolean heldSlot, final Runnable bound) {
        bound.run();
        final int released = jdbcClient.sql("""
                        UPDATE bulk_inflight SET bulk_id = NULL, hearing_id = NULL, taken_at = NULL
                        WHERE bulk_id = :bulkId AND hearing_id = :hearingId""")
                .param("bulkId", bulkId)
                .param("hearingId", hearingId)
                .update();
        if (released != (heldSlot ? 1 : 0)) {
            throw new IllegalStateException("A slot release changed " + released + " rows");
        }
    }

    /**
     * Recomputes the batch's counts and, once no row is open, its status.
     *
     * @param jdbcClient the JDBC client, in the caller's transaction
     * @param bulkId     the batch
     * @param bound      run before the statement: the caller's transaction bounds
     * @throws IllegalStateException when the roll-up changed other than the one batch row
     */
    /* default */ static void rollUp(final JdbcClient jdbcClient, final UUID bulkId, final Runnable bound) {
        bound.run();
        exactlyOne(jdbcClient.sql("""
                        UPDATE bulk_resulting b
                           SET hearing_count = s.total, not_taken_count = s.not_taken, done_count = s.done,
                               failed_count = s.failed,
                               status = CASE WHEN s.open > 0 THEN b.status
                                             WHEN s.done = s.total - s.not_taken THEN 'COMPLETED'
                                             WHEN s.done > 0 THEN 'PARTIAL'
                                             ELSE 'FAILED' END
                          FROM (SELECT count(*) AS total,
                                       count(*) FILTER (WHERE status = 'NOT_TAKEN') AS not_taken,
                                       count(*) FILTER (WHERE status IN ('SUCCESS', 'SHARED_ELSEWHERE')) AS done,
                                       count(*) FILTER (WHERE status IN ('PENDING', 'IN_PROGRESS', 'UNCONFIRMED'))
                                           AS open,
                                       count(*) FILTER (WHERE status NOT IN ('SUCCESS', 'SHARED_ELSEWHERE', 'NOT_TAKEN',
                                                                             'PENDING', 'IN_PROGRESS', 'UNCONFIRMED'))
                                           AS failed
                                  FROM bulk_resulting_hearing WHERE bulk_id = :bulkId) s
                         WHERE b.bulk_id = :bulkId""")
                .param("bulkId", bulkId)
                .update(), "batch roll-up");
    }

    /**
     * Asserts that a slot or batch write changed exactly one row; otherwise throws, so that the
     * transaction rolls back (004 data model, slot writes).
     *
     * @param changed the update count
     * @param write   the write's name, for the log
     */
    /* default */ static void exactlyOne(final int changed, final String write) {
        if (changed != ONE_ROW) {
            throw new IllegalStateException("The " + write + " changed " + changed + " rows");
        }
    }
}

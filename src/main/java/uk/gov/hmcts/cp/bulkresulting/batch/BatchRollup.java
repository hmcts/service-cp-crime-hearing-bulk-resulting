package uk.gov.hmcts.cp.bulkresulting.batch;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.Rollup;

/**
 * The slot release and batch roll-up every final move makes in its own transaction (004 FR-012,
 * FR-014), after it has locked the batch, then the slot, and made its compare-and-set. A roll-up that
 * changes the batch is told to the pipeline's hook, in the transaction.
 */
final class BatchRollup {

    private static final int ONE_ROW = 1;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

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
     * @param observer   the pipeline's hook
     * @throws IllegalStateException when the release changed other than the one slot held, so that the
     *                               whole transaction rolls back (004 data model, slot writes)
     */
    /* default */ static void freeSlotAndRollUp(final JdbcClient jdbcClient, final UUID bulkId, final UUID hearingId,
                                                 final boolean heldSlot, final Runnable bound,
                                                 final PipelineObserver observer) {
        freeSlot(jdbcClient, bulkId, hearingId, heldSlot, bound);
        rollUp(jdbcClient, bulkId, bound, observer);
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
     * @param observer   the pipeline's hook, told when the roll-up changed
     * @throws IllegalStateException when the roll-up changed other than the one batch row
     */
    /* default */ static void rollUp(final JdbcClient jdbcClient, final UUID bulkId, final Runnable bound,
                                      final PipelineObserver observer) {
        bound.run();
        final List<Change> changes = jdbcClient.sql("""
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
                                           AS failed,
                                       (SELECT COALESCE(jsonb_object_agg(f.status, f.n), '{}'::jsonb)
                                          FROM (SELECT status, count(*) AS n FROM bulk_resulting_hearing
                                                 WHERE bulk_id = :bulkId
                                                   AND status NOT IN ('PENDING', 'IN_PROGRESS', 'UNCONFIRMED')
                                                 GROUP BY status) f) AS finals
                                  FROM bulk_resulting_hearing WHERE bulk_id = :bulkId) s,
                               bulk_resulting old
                         WHERE b.bulk_id = :bulkId AND old.bulk_id = b.bulk_id
                        RETURNING old.status AS old_status, old.hearing_count AS old_hearings,
                                  old.not_taken_count AS old_not_taken, old.done_count AS old_done,
                                  old.failed_count AS old_failed, b.status, b.hearing_count, b.not_taken_count,
                                  b.done_count, b.failed_count, s.finals::text AS finals, b.created_at,
                                  COALESCE(b.batch_ref, b.bulk_id) AS log_ref""")
                .param("bulkId", bulkId)
                .query((rs, rowNum) -> new Change(
                        new Rollup(rs.getString("old_status"), rs.getInt("old_hearings"), rs.getInt("old_not_taken"),
                                rs.getInt("old_done"), rs.getInt("old_failed")),
                        new Rollup(rs.getString("status"), rs.getInt("hearing_count"), rs.getInt("not_taken_count"),
                                rs.getInt("done_count"), rs.getInt("failed_count")),
                        rs.getString("finals"), rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("log_ref", UUID.class)))
                .list();
        exactlyOne(changes.size(), "batch roll-up");
        final Change change = changes.getFirst();
        if (!change.previous().equals(change.current())) {
            observer.batchRolledUp(new BulkRef(bulkId, change.logRef()), change.previous(), change.current(),
                    counts(change.finals()), change.createdAt());
        }
    }

    private static Map<String, Integer> counts(final String finals) {
        final Map<String, Integer> counts = new TreeMap<>();
        MAPPER.readTree(finals).properties().forEach(entry -> counts.put(entry.getKey(), entry.getValue().asInt()));
        return Map.copyOf(counts);
    }

    /** A roll-up's statement: the batch before and after, its rows by final status, and its facts. */
    private record Change(Rollup previous, Rollup current, String finals, OffsetDateTime createdAt, UUID logRef) {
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

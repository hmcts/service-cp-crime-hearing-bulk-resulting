package uk.gov.hmcts.cp.bulkresulting.batch;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;

/**
 * The public entry through which 005's outcome events reach 004's slot release and batch roll-up
 * ({@link BatchRollup}), in the applying transaction, with 004's lock order and rule unchanged: the
 * batch locked, then the row's slot, then the caller's compare-and-set on the row, then the slot freed
 * and the batch rolled up (005 plan.md, Roll-up and Transaction boundary).
 */
public class OutcomeRollup {

    private final JdbcClient jdbcClient;
    private final PipelineObserver observer;

    /**
     * Creates the entry.
     *
     * @param jdbcClient the JDBC client, in the caller's transaction
     * @param observer   the pipeline's hook, told by the roll-up of a change to the batch
     */
    public OutcomeRollup(final JdbcClient jdbcClient, final PipelineObserver observer) {
        this.jdbcClient = jdbcClient;
        this.observer = observer;
    }

    /**
     * Locks the batch, then the row's slot if it holds one, before the caller's compare-and-set.
     *
     * @param bulkId    the batch
     * @param hearingId the hearing
     * @return whether the row holds a slot, now locked
     */
    public boolean lockBatchAndSlot(final UUID bulkId, final UUID hearingId) {
        jdbcClient.sql("SELECT bulk_id FROM bulk_resulting WHERE bulk_id = :bulkId FOR UPDATE")
                .param("bulkId", bulkId).query(UUID.class).single();
        return jdbcClient.sql("""
                        SELECT token_id FROM bulk_inflight
                        WHERE bulk_id = :bulkId AND hearing_id = :hearingId FOR UPDATE""")
                .param("bulkId", bulkId).param("hearingId", hearingId).query(Integer.class).optional().isPresent();
    }

    /**
     * After the caller's compare-and-set: frees the row's slot if it held one and recomputes the
     * batch's counts and, once no row is open, its status.
     *
     * @param bulkId    the batch
     * @param hearingId the hearing
     * @param heldSlot  what {@link #lockBatchAndSlot} answered
     * @throws IllegalStateException when the release or roll-up changed other than one row, so that the
     *                               whole transaction rolls back
     */
    public void freeSlotAndRollUp(final UUID bulkId, final UUID hearingId, final boolean heldSlot) {
        BatchRollup.freeSlotAndRollUp(jdbcClient, bulkId, hearingId, heldSlot, BatchRollup.UNBOUNDED, observer);
    }
}

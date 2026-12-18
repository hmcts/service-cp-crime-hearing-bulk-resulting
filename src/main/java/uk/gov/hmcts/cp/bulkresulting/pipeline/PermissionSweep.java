package uk.gov.hmcts.cp.bulkresulting.pipeline;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;

/**
 * The permission sweep (FR-018b; plan.md, Permission withdrawn): when a row's access re-check finds
 * the submitter's permission gone, that row and every row of its batch not yet past the re-check
 * become NOT_ELIGIBLE (PERMISSION_WITHDRAWN) together, releasing their slots; nothing is written to
 * hearing. The store does it in one transaction, validating the initiating claim under its locks
 * first. Logs the batch's log reference, the hearing id and the count only.
 */
public class PermissionSweep {

    private static final Logger LOGGER = LoggerFactory.getLogger(PermissionSweep.class);

    private final HearingRows rows;

    /**
     * Creates the sweep.
     *
     * @param rows the row store
     */
    public PermissionSweep(final HearingRows rows) {
        this.rows = rows;
    }

    /**
     * Sweeps the batch of a row whose re-check found the permission gone.
     *
     * @param row    the claimed row that found it
     * @param detail the bounded detail
     * @return false when the initiating row's claim, version or deadline no longer held, so nothing was written
     */
    public boolean sweep(final PipelineRow row, final String detail) {
        final int moved = rows.withdrawPermission(row, detail);
        if (moved > 0) {
            LOGGER.info("Permission withdrawn: batch={}, hearing={}, rows withdrawn={}", row.batch().logRef(),
                    row.ref().hearingId(), moved);
        }
        return moved > 0;
    }
}

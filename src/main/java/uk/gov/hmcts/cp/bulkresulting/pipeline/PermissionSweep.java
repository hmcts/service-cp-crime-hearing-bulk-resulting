package uk.gov.hmcts.cp.bulkresulting.pipeline;

import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;

/** The permission sweep (FR-018b). Not built yet: only the initiating row is moved. */
public class PermissionSweep {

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
     * @return false when the initiating row's write was lost
     */
    public boolean sweep(final PipelineRow row, final String detail) {
        return rows.finish(row, row.rowVersion(), FinalOutcome.PERMISSION_WITHDRAWN, detail);
    }
}

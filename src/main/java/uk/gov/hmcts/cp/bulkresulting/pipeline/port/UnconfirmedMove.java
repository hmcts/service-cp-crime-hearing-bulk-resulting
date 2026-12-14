package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.HearingRowRef;

/** Moves a claimed row to UNCONFIRMED under the worker's claim (row-contract.md). 006 supplies it. */
public interface UnconfirmedMove {

    /**
     * One fenced transaction; false when the compare-and-set was lost.
     *
     * @param row        the row
     * @param rowVersion the version the worker holds
     * @param claimToken the worker's claim
     * @return whether the move committed
     */
    boolean moveToUnconfirmed(HearingRowRef row, int rowVersion, UUID claimToken);
}

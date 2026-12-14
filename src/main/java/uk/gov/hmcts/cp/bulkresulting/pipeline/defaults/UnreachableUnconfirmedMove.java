package uk.gov.hmcts.cp.bulkresulting.pipeline.defaults;

import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.HearingRowRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;

/** 004's default: never called, as 004's rule never says UNCONFIRM; start-up refuses a mixed pair. */
public class UnreachableUnconfirmedMove implements UnconfirmedMove {

    @Override
    public boolean moveToUnconfirmed(final HearingRowRef row, final int rowVersion, final UUID claimToken) {
        throw new IllegalStateException("UNCONFIRM decided with 004's default move: a mixed expired-wait pair");
    }
}

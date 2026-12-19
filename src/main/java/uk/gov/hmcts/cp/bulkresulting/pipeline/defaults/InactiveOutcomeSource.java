package uk.gov.hmcts.cp.bulkresulting.pipeline.defaults;

import uk.gov.hmcts.cp.bulkresulting.pipeline.port.OutcomeSource;

/** 004's default: never active, so dispatch {@code on} stays closed until 005's source runs. */
public class InactiveOutcomeSource implements OutcomeSource {

    @Override
    public boolean active() {
        return false;
    }
}

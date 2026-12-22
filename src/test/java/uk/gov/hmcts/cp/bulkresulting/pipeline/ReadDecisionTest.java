package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ReadDecisionTest {

    @Test
    void a_settled_read_should_refuse_success_which_needs_its_sharer_and_day() {
        assertThatThrownBy(() -> new ReadDecision.Settled(FinalOutcome.SUCCESS, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

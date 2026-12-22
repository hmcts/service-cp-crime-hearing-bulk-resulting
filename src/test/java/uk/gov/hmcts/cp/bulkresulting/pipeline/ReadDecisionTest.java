package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ReadDecisionTest {

    @Test
    void a_settled_read_should_refuse_success_which_needs_its_day() {
        assertThatThrownBy(() -> new ReadDecision.Settled(FinalOutcome.SUCCESS, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void a_settled_read_should_refuse_any_outcome_whose_status_is_success() {
        assertThatThrownBy(() -> new ReadDecision.Settled(new FinalOutcome("SUCCESS", null), null))
                .as("an equal outcome built apart").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReadDecision.Settled(new FinalOutcome("SUCCESS", "PARTLY_SHARED"), null))
                .as("SUCCESS with a code").isInstanceOf(IllegalArgumentException.class);
    }
}

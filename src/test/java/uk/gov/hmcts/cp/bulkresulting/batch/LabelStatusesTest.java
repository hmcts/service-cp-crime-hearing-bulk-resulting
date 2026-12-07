package uk.gov.hmcts.cp.bulkresulting.batch;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class LabelStatusesTest {

    @Test
    void failed_to_share_should_be_the_five_failure_statuses() {
        assertThat(LabelStatuses.FAILED_TO_SHARE).containsExactlyInAnyOrder("DRAFT_IN_PROGRESS", "CONFLICT",
                "VALIDATION_FAILED", "TECHNICAL_FAILURE", "NOT_SHARED");
    }

    @Test
    void failed_to_share_should_not_hold_a_shared_not_eligible_or_slots_unavailable_status() {
        assertThat(LabelStatuses.FAILED_TO_SHARE).doesNotContainAnyElementsOf(
                List.of("SUCCESS", "SHARED_ELSEWHERE", "NOT_ELIGIBLE", "SLOTS_UNAVAILABLE"));
    }

    @Test
    void not_taken_should_be_ignored_for_the_label_and_in_no_group() {
        assertThat(LabelStatuses.IGNORED_FOR_LABEL).isEqualTo("NOT_TAKEN");
        assertThat(LabelStatuses.FAILED_TO_SHARE).doesNotContain("NOT_TAKEN");
        assertThat(LabelStatuses.IN_FLIGHT).doesNotContain("NOT_TAKEN");
        assertThat(LabelStatuses.SHARED_BY_BULK).doesNotContain("NOT_TAKEN");
    }

    @Test
    void in_flight_should_be_pending_in_progress_and_unconfirmed() {
        assertThat(LabelStatuses.IN_FLIGHT).containsExactlyInAnyOrder("PENDING", "IN_PROGRESS", "UNCONFIRMED");
    }

    @Test
    void shared_by_bulk_should_be_success_and_shared_elsewhere() {
        assertThat(LabelStatuses.SHARED_BY_BULK).containsExactlyInAnyOrder("SUCCESS", "SHARED_ELSEWHERE");
    }

    @Test
    void the_groups_should_not_overlap() {
        final List<String> all = new ArrayList<>(LabelStatuses.IN_FLIGHT);
        all.addAll(LabelStatuses.FAILED_TO_SHARE);
        all.addAll(LabelStatuses.SHARED_BY_BULK);

        assertThat(all).doesNotHaveDuplicates();
    }
}

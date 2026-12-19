package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D1;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D2;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.attendanceId;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.row;

import java.util.List;
import org.junit.jupiter.api.Test;

class StepPlannerTest {

    @Test
    void plan_after_the_save_should_send_the_first_defendant_read() {
        assertThat(StepPlanner.plan(row(Step.DRAFT_SAVED, null, List.of(), null, 0, false)))
                .isEqualTo(new NextAction.SendAttendance(D1));
    }

    @Test
    void plan_after_a_confirmation_should_send_the_next_defendant_and_each_defendant_once() {
        assertThat(StepPlanner.plan(row(Step.ATTENDANCE_SENT, null, List.of(D1), attendanceId(D1), 0, false)))
                .isEqualTo(new NextAction.SendAttendance(D2));
        assertThat(PipelineFixtures.targets().distinctDefendantIds()).containsExactly(D1, D2);
    }

    @Test
    void plan_with_every_defendant_confirmed_should_be_the_share() {
        assertThat(StepPlanner.plan(row(Step.ATTENDANCE_SENT, null, List.of(D1, D2), attendanceId(D2), 0, false)))
                .isEqualTo(new NextAction.Share());
    }

    @Test
    void plan_with_a_defendant_awaited_should_wait_for_its_outcome() {
        assertThat(StepPlanner.plan(row(Step.ATTENDANCE_SENT, D1, List.of(), attendanceId(D1), 0, false)))
                .isEqualTo(new NextAction.AwaitOutcome());
    }

    @Test
    void plan_of_a_row_not_read_should_be_the_read() {
        assertThat(StepPlanner.plan(row(null, null, List.of(), null, 0, false))).isEqualTo(new NextAction.Read());
    }

    @Test
    void plan_of_a_row_read_should_be_the_save() {
        assertThat(StepPlanner.plan(row(Step.READ, null, List.of(), null, 0, false))).isEqualTo(new NextAction.Save());
    }

    @Test
    void plan_with_the_save_recorded_as_sent_should_wait_for_its_outcome_and_never_send_attendance() {
        assertThat(StepPlanner.plan(row(Step.DRAFT_SENT, null, List.of(), "id", 0, false)))
                .isEqualTo(new NextAction.AwaitOutcome());
    }

    @Test
    void plan_with_the_share_recorded_as_sent_should_wait_for_its_outcome() {
        assertThat(StepPlanner.plan(row(Step.SHARE_SENT, null, List.of(D1, D2), "id", 0, false)))
                .isEqualTo(new NextAction.AwaitOutcome());
    }
}

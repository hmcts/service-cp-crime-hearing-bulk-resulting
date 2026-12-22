package uk.gov.hmcts.cp.bulkresulting.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSubmission;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchReads;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchSubmissionService;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitRequestRefusedException;

@DisplayName("POST /batches: a body the mapper refuses reaches the submit observer once (003 plan, Logging)")
class BatchesControllerTest {

    private static final String USER = "77777777-7777-4777-8777-777777777777";

    private final BatchSubmissionService submissions = mock(BatchSubmissionService.class);
    private final BatchesController controller = new BatchesController(submissions, mock(BatchReads.class));

    @Test
    void a_body_the_mapper_refuses_should_be_reported_with_its_hearing_count_and_the_refusal_passed_on() {
        final BatchSubmission body = new BatchSubmission().courtCentreId(UUID.randomUUID())
                .hearingDate(LocalDate.of(2026, 12, 1)).hearingIds(List.of(UUID.randomUUID(), UUID.randomUUID()));

        final Throwable thrown = catchThrowable(() -> controller.submitBatch(USER, body, null));

        assertThat(thrown).isInstanceOf(SubmitRequestRefusedException.class);
        verify(submissions).requestRefused(2);
        verify(submissions, never()).submit(any(), any());
    }

    @Test
    void a_body_the_mapper_refuses_with_no_hearing_ids_should_be_reported_as_none_requested() {
        final Throwable thrown = catchThrowable(() -> controller.submitBatch(USER, new BatchSubmission(), null));

        assertThat(thrown).isInstanceOf(SubmitRequestRefusedException.class);
        verify(submissions).requestRefused(0);
    }

    @Test
    void a_refusal_from_the_submit_itself_should_not_be_reported_again_by_the_controller() {
        final SubmitRequestRefusedException refused = new SubmitRequestRefusedException(
                SubmitRequestRefusedException.Code.INVALID_REQUEST, "A hearing id is repeated");
        when(submissions.submit(any(), any())).thenThrow(refused);
        final UUID hearing = UUID.randomUUID();
        final BatchSubmission body = new BatchSubmission().bulkId(UUID.randomUUID()).courtCentreId(UUID.randomUUID())
                .hearingDate(LocalDate.of(2026, 12, 1)).hearingIds(List.of(hearing, hearing));

        final Throwable thrown = catchThrowable(() -> controller.submitBatch(USER, body, null));

        assertThat(thrown).isSameAs(refused);
        verify(submissions, never()).requestRefused(anyInt());
    }
}

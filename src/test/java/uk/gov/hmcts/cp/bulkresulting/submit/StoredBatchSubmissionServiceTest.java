package uk.gov.hmcts.cp.bulkresulting.submit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.cp.bulkresulting.submit.SubmissionFixtures.COURT;
import static uk.gov.hmcts.cp.bulkresulting.submit.SubmissionFixtures.DAY;
import static uk.gov.hmcts.cp.bulkresulting.submit.SubmissionFixtures.submission;
import static uk.gov.hmcts.cp.bulkresulting.submit.SubmissionFixtures.wdn;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uk.gov.hmcts.cp.bulkresulting.search.BoundedParallel;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BatchStore;
import uk.gov.hmcts.cp.bulkresulting.submit.port.Hearings;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitterProfiles;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;

@DisplayName("Batch submit (003 FR-001 to FR-006, FR-020 to FR-024, as far as this slice builds them)")
class StoredBatchSubmissionServiceTest {

    private static final UUID USER = UUID.fromString("66666666-6666-4666-8666-666666666666");
    private static final CallerContext CALLER = new CallerContext(USER.toString(), Optional.empty());
    private static final SubmitterProfile CLERK = new SubmitterProfile(USER, "Ada", "Clerk");
    private static final UUID H1 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final UUID H2 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000002");
    private static final UUID CASE1 = UUID.fromString("cccccccc-0000-4000-8000-000000000001");
    private static final UUID CASE2 = UUID.fromString("cccccccc-0000-4000-8000-000000000002");
    private static final UUID DEFENDANT = UUID.fromString("dddddddd-0000-4000-8000-000000000001");

    private final SubmitterProfiles profiles = mock(SubmitterProfiles.class);
    private final Hearings hearings = mock(Hearings.class);
    private final BatchStore store = mock(BatchStore.class);
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final StoredBatchSubmissionService service = new StoredBatchSubmissionService(profiles, hearings, store,
            new BoundedParallel(executor, 2), new StoredBatchSubmissionService.Settings(2, TemplateValidationMode.LOG_ONLY));

    @AfterEach
    void stopExecutor() {
        executor.close();
    }

    private void hearingsFound() {
        when(hearings.hearing(eq(H1), any())).thenReturn(Optional.of(
                new HearingFacts(H1, COURT, List.of(DAY), List.of(CASE1), Set.of(DEFENDANT))));
        when(hearings.hearing(eq(H2), any())).thenReturn(Optional.of(
                new HearingFacts(H2, COURT, List.of(DAY), List.of(CASE2, CASE1), Set.of())));
    }

    @Nested
    @DisplayName("Accepted")
    class Accepted {

        @Test
        void submit_of_valid_hearings_should_record_everything_the_batch_needs_and_answer_202() {
            final UUID bulkId = UUID.randomUUID();
            final Submission submission = submission(bulkId, List.of(H2, H1));
            when(store.find(bulkId)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            hearingsFound();
            when(store.take(any())).thenReturn(Optional.of(new SubmitResult.Accepted(bulkId, 2, List.of())));

            final SubmitResult.Accepted answer = service.submit(CALLER, submission);

            assertThat(answer).isEqualTo(new SubmitResult.Accepted(bulkId, 2, List.of()));
            final ArgumentCaptor<NewBatch> taken = ArgumentCaptor.forClass(NewBatch.class);
            verify(store).take(taken.capture());
            final NewBatch batch = taken.getValue();
            assertThat(batch.submission()).isEqualTo(submission);
            assertThat(batch.createdBy()).isEqualTo(USER);
            assertThat(batch.requestHash()).isEqualTo(RequestFingerprint.compute(submission));
            assertThat(batch.courtClerk()).isEqualTo(CLERK);
            assertThat(batch.mode()).isEqualTo(TemplateValidationMode.LOG_ONLY);
            assertThat(batch.batchRef()).isNull();
            assertThat(batch.caseIdsByHearing()).isEqualTo(Map.of(H1, List.of(CASE1), H2, List.of(CASE2, CASE1)));
        }

        @Test
        void submit_with_a_defendant_id_as_bulk_id_should_record_a_telemetry_reference() {
            when(store.find(DEFENDANT)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            hearingsFound();
            when(store.take(any())).thenReturn(Optional.of(new SubmitResult.Accepted(DEFENDANT, 1, List.of())));

            service.submit(CALLER, submission(DEFENDANT, List.of(H1)));

            final ArgumentCaptor<NewBatch> taken = ArgumentCaptor.forClass(NewBatch.class);
            verify(store).take(taken.capture());
            assertThat(taken.getValue().batchRef()).isNotNull().isNotEqualTo(DEFENDANT);
        }

        @Test
        void submit_when_every_hearing_is_held_elsewhere_should_answer_409_with_every_hearing() {
            final UUID bulkId = UUID.randomUUID();
            when(store.find(bulkId)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            hearingsFound();
            when(store.take(any())).thenReturn(Optional.of(new SubmitResult.NoneTaken(bulkId, List.of(H1, H2))));

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H2, H1))))
                    .isInstanceOfSatisfying(NoHearingsTakenException.class,
                        refused -> assertThat(refused.getHearingIds()).containsExactly(H1, H2));
        }
    }

    @Nested
    @DisplayName("Request checks, before any call (FR-002, FR-004)")
    class RequestChecks {

        @Test
        void submit_with_a_repeated_hearing_id_should_be_refused_as_an_invalid_request_with_no_call() {
            assertRefused(submission(UUID.randomUUID(), List.of(H1, H1)),
                    SubmitRequestRefusedException.Code.INVALID_REQUEST);
        }

        @Test
        void submit_with_no_hearing_should_be_refused_as_an_invalid_request() {
            assertRefused(submission(UUID.randomUUID(), List.of()), SubmitRequestRefusedException.Code.INVALID_REQUEST);
        }

        @Test
        void submit_with_no_template_line_should_be_refused_as_an_invalid_request() {
            assertRefused(new Submission(UUID.randomUUID(), COURT, DAY, List.of(H1), List.of(),
                    AttendanceType.NOT_PRESENT), SubmitRequestRefusedException.Code.INVALID_REQUEST);
        }

        @Test
        void submit_of_more_hearings_than_the_batch_size_should_be_refused_with_no_profile_or_hearing_read() {
            final UUID bulkId = UUID.randomUUID();
            when(store.find(bulkId)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1, H2, UUID.randomUUID()))))
                    .isInstanceOfSatisfying(SubmitRequestRefusedException.class,
                        refused -> assertThat(refused.getCode())
                                .isEqualTo(SubmitRequestRefusedException.Code.BATCH_SIZE_EXCEEDED));
            verifyNoInteractions(profiles, hearings);
            verify(store, never()).take(any());
        }

        private void assertRefused(final Submission submission, final SubmitRequestRefusedException.Code code) {
            assertThatThrownBy(() -> service.submit(CALLER, submission))
                    .isInstanceOfSatisfying(SubmitRequestRefusedException.class,
                        refused -> assertThat(refused.getCode()).isEqualTo(code));
            verifyNoInteractions(profiles, hearings, store);
        }
    }

    @Nested
    @DisplayName("Replay (FR-003)")
    class Replay {

        @Test
        void submit_of_the_same_content_by_the_same_user_should_answer_as_recorded_with_no_check_repeated() {
            final UUID bulkId = UUID.randomUUID();
            // Three hearings although the batch size is now 2: a replay is answered before the size check.
            final Submission submission = submission(bulkId, List.of(H1, H2, CASE1));
            final SubmitResult.Accepted recorded = new SubmitResult.Accepted(bulkId, 2, List.of(CASE1));
            when(store.find(bulkId)).thenReturn(Optional.of(
                    new RecordedBatch(USER, RequestFingerprint.compute(submission), recorded)));

            assertThat(service.submit(CALLER, submission)).isEqualTo(recorded);
            verifyNoInteractions(profiles, hearings);
            verify(store, never()).take(any());
        }

        @Test
        void submit_replaying_a_refused_batch_should_answer_the_same_409() {
            final UUID bulkId = UUID.randomUUID();
            final Submission submission = submission(bulkId, List.of(H1));
            when(store.find(bulkId)).thenReturn(Optional.of(new RecordedBatch(USER, RequestFingerprint.compute(submission),
                    new SubmitResult.NoneTaken(bulkId, List.of(H1)))));

            assertThatThrownBy(() -> service.submit(CALLER, submission)).isInstanceOf(NoHearingsTakenException.class);
        }

        @Test
        void submit_of_a_bulk_id_kept_for_another_user_should_be_refused_as_reused() {
            final UUID bulkId = UUID.randomUUID();
            final Submission submission = submission(bulkId, List.of(H1));
            when(store.find(bulkId)).thenReturn(Optional.of(new RecordedBatch(UUID.randomUUID(),
                    RequestFingerprint.compute(submission), new SubmitResult.Accepted(bulkId, 1, List.of()))));

            assertThatThrownBy(() -> service.submit(CALLER, submission)).isInstanceOf(BulkIdReusedException.class);
            verifyNoInteractions(profiles, hearings);
        }

        @Test
        void submit_of_a_bulk_id_kept_with_other_content_should_be_refused_as_reused() {
            final UUID bulkId = UUID.randomUUID();
            when(store.find(bulkId)).thenReturn(Optional.of(new RecordedBatch(USER,
                    RequestFingerprint.compute(submission(bulkId, List.of(H1, H2))),
                    new SubmitResult.Accepted(bulkId, 2, List.of()))));

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1))))
                    .isInstanceOf(BulkIdReusedException.class);
        }

        @Test
        void submit_losing_the_insert_race_to_the_same_submission_should_answer_as_the_winner_recorded() {
            final UUID bulkId = UUID.randomUUID();
            final Submission submission = submission(bulkId, List.of(H1));
            final SubmitResult.Accepted recorded = new SubmitResult.Accepted(bulkId, 1, List.of());
            when(store.find(bulkId)).thenReturn(Optional.empty())
                    .thenReturn(Optional.of(new RecordedBatch(USER, RequestFingerprint.compute(submission), recorded)));
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            hearingsFound();
            when(store.take(any())).thenReturn(Optional.empty());

            assertThat(service.submit(CALLER, submission)).isEqualTo(recorded);
        }

        @Test
        void submit_losing_the_insert_race_to_other_content_should_be_refused_as_reused() {
            final UUID bulkId = UUID.randomUUID();
            when(store.find(bulkId)).thenReturn(Optional.empty()).thenReturn(Optional.of(new RecordedBatch(
                    UUID.randomUUID(), "other", new SubmitResult.Accepted(bulkId, 1, List.of()))));
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            hearingsFound();
            when(store.take(any())).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1))))
                    .isInstanceOf(BulkIdReusedException.class);
        }

        @Test
        void submit_losing_the_insert_race_with_nothing_to_read_back_should_be_store_unavailable() {
            final UUID bulkId = UUID.randomUUID();
            when(store.find(bulkId)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            hearingsFound();
            when(store.take(any())).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1))))
                    .isInstanceOf(BatchStoreUnavailableException.class);
        }

        @Test
        void submit_when_the_store_fails_should_pass_the_failure_on() {
            final UUID bulkId = UUID.randomUUID();
            when(store.find(bulkId)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            hearingsFound();
            when(store.take(any())).thenThrow(new BatchStoreUnavailableException("down", null));

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1))))
                    .isInstanceOf(BatchStoreUnavailableException.class);
        }
    }

    @Nested
    @DisplayName("Hearings")
    class HearingReads {

        @Test
        void submit_with_hearings_hearing_does_not_return_should_name_each_and_take_nothing() {
            final UUID bulkId = UUID.randomUUID();
            final UUID missing = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000009");
            when(store.find(bulkId)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            hearingsFound();
            when(hearings.hearing(eq(missing), any())).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(missing, H1))))
                    .isInstanceOfSatisfying(HearingCheckRefusedException.class, refused -> {
                        assertThat(refused.getCode()).isEqualTo("HEARING_NOT_FOUND");
                        assertThat(refused.getHearingIds()).containsExactly(missing);
                    });
            verify(store, never()).take(any());
        }

        @Test
        void submit_when_hearing_fails_should_pass_the_failure_on_and_take_nothing() {
            final UUID bulkId = UUID.randomUUID();
            when(store.find(bulkId)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            when(hearings.hearing(any(), any())).thenThrow(new CpDependencyException("hearing",
                    CpDependencyException.Kind.UNAVAILABLE, 503, "hearing is unavailable"));

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1))))
                    .isInstanceOf(CpDependencyException.class);
            verify(store, never()).take(any());
        }

        @Test
        void submit_should_read_every_hearing_as_the_submitter() {
            final UUID bulkId = UUID.randomUUID();
            when(store.find(bulkId)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            hearingsFound();
            when(store.take(any())).thenReturn(Optional.of(new SubmitResult.Accepted(bulkId, 2, List.of())));

            service.submit(CALLER, new Submission(bulkId, COURT, DAY, List.of(H1, H2), List.of(wdn()),
                    AttendanceType.BY_VIDEO));

            verify(hearings).hearing(H1, CALLER);
            verify(hearings).hearing(H2, CALLER);
        }
    }
}

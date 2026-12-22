package uk.gov.hmcts.cp.bulkresulting.submit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import uk.gov.hmcts.cp.bulkresulting.search.BoundedParallel;
import uk.gov.hmcts.cp.bulkresulting.search.TooManyResultsException;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BatchStore;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BulkListings;
import uk.gov.hmcts.cp.bulkresulting.submit.port.CourtCentres;
import uk.gov.hmcts.cp.bulkresulting.submit.port.Hearings;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitterProfiles;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateCheck;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateChecker;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateProblem;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateRefusedException;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;

@DisplayName("Batch submit (003 FR-001 to FR-011, FR-020 to FR-024)")
class StoredBatchSubmissionServiceTest {

    private static final UUID USER = UUID.fromString("66666666-6666-4666-8666-666666666666");
    private static final CallerContext CALLER = new CallerContext(USER.toString(), Optional.empty());
    private static final SubmitterProfile CLERK = new SubmitterProfile(USER, "Ada", "Clerk");
    private static final UUID H1 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final UUID H2 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000002");
    private static final UUID CASE1 = UUID.fromString("cccccccc-0000-4000-8000-000000000001");
    private static final UUID CASE2 = UUID.fromString("cccccccc-0000-4000-8000-000000000002");
    private static final UUID DEFENDANT = UUID.fromString("dddddddd-0000-4000-8000-000000000001");
    private static final UUID OTHER_COURT = UUID.fromString("11111111-1111-4111-8111-999999999999");
    private static final String OU_CODE = "B01ZZ00";
    private static final String ENF = "ENF";
    private static final String ENF_AUTO = "ENF_AUTO";

    private final SubmitterProfiles profiles = mock(SubmitterProfiles.class);
    private final CourtCentres courts = mock(CourtCentres.class);
    private final Hearings hearings = mock(Hearings.class);
    private final BulkBusinessTypes businessTypes = mock(BulkBusinessTypes.class);
    private final BulkListings listings = mock(BulkListings.class);
    private final BatchStore store = mock(BatchStore.class);
    private final TemplateChecker templates = mock(TemplateChecker.class);
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final StoredBatchSubmissionService service = new StoredBatchSubmissionService(
            new StoredBatchSubmissionService.Reads(profiles, courts, hearings, businessTypes, listings), store, templates,
            new BoundedParallel(executor, 2), new StoredBatchSubmissionService.Settings(2, TemplateValidationMode.LOG_ONLY));

    /** By default the court has an OU code and both hearings are listed in an {@code ENF} session. */
    @BeforeEach
    void courtAndListingConfirmEveryHearing() {
        when(courts.ouCode(eq(COURT), any())).thenReturn(Optional.of(OU_CODE));
        when(businessTypes.current(any())).thenReturn(Set.of(ENF, ENF_AUTO));
        when(listings.listed(eq(OU_CODE), eq(DAY), eq(ENF), any())).thenReturn(new ListedHearings(Set.of(H1, H2), false));
        when(listings.listed(eq(OU_CODE), eq(DAY), eq(ENF_AUTO), any())).thenReturn(new ListedHearings(Set.of(), false));
    }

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
            verifyNoInteractions(profiles, courts, hearings, businessTypes, listings);
            verify(store, never()).take(any());
        }

        private void assertRefused(final Submission submission, final SubmitRequestRefusedException.Code code) {
            assertThatThrownBy(() -> service.submit(CALLER, submission))
                    .isInstanceOfSatisfying(SubmitRequestRefusedException.class,
                        refused -> assertThat(refused.getCode()).isEqualTo(code));
            verifyNoInteractions(profiles, courts, hearings, businessTypes, listings, store);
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
            verifyNoInteractions(profiles, courts, hearings, businessTypes, listings);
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

    @Nested
    @DisplayName("Court and hearing checks (FR-007, FR-008, FR-011)")
    class CourtAndHearings {

        @Test
        void submit_should_read_the_court_after_the_profile_and_before_any_hearing_as_the_submitter() {
            final UUID bulkId = UUID.randomUUID();
            when(store.find(bulkId)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            hearingsFound();
            when(store.take(any())).thenReturn(Optional.of(new SubmitResult.Accepted(bulkId, 1, List.of())));

            service.submit(CALLER, submission(bulkId, List.of(H1)));

            final InOrder order = inOrder(profiles, courts, hearings);
            order.verify(profiles).profile(CALLER);
            order.verify(courts).ouCode(COURT, CALLER);
            order.verify(hearings).hearing(H1, CALLER);
        }

        @Test
        void submit_for_a_court_reference_data_does_not_hold_should_be_court_not_found_with_no_hearing_read() {
            final UUID bulkId = UUID.randomUUID();
            when(store.find(bulkId)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            when(courts.ouCode(eq(COURT), any())).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1))))
                    .isInstanceOfSatisfying(SubmitRequestRefusedException.class,
                        refused -> assertThat(refused.getCode())
                                .isEqualTo(SubmitRequestRefusedException.Code.COURT_NOT_FOUND));
            verifyNoInteractions(hearings, businessTypes, listings);
            verify(store, never()).take(any());
        }

        @Test
        void submit_when_the_court_read_fails_should_pass_the_failure_on_with_no_hearing_read() {
            final UUID bulkId = UUID.randomUUID();
            when(store.find(bulkId)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            when(courts.ouCode(eq(COURT), any())).thenThrow(new CpDependencyException("referencedata",
                    CpDependencyException.Kind.ACCESS_DENIED, 403, "reference data refused the user"));

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1))))
                    .isInstanceOf(CpDependencyException.class);
            verifyNoInteractions(hearings, businessTypes, listings);
            verify(store, never()).take(any());
        }

        @Test
        void submit_with_a_hearing_at_another_court_should_name_it_and_read_no_listing() {
            final UUID bulkId = UUID.randomUUID();
            when(store.find(bulkId)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            hearingsFound();
            when(hearings.hearing(eq(H2), any())).thenReturn(Optional.of(
                    new HearingFacts(H2, OTHER_COURT, List.of(DAY), List.of(CASE2), Set.of())));

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1, H2))))
                    .isInstanceOfSatisfying(HearingCheckRefusedException.class, refused -> {
                        assertThat(refused.getCode()).isEqualTo("HEARING_NOT_AT_COURT");
                        assertThat(refused.getHearingIds()).containsExactly(H2);
                    });
            verifyNoInteractions(businessTypes, listings);
            verify(store, never()).take(any());
        }

        @Test
        void submit_with_a_hearing_not_sitting_on_the_date_should_name_it_and_take_nothing() {
            final UUID bulkId = UUID.randomUUID();
            when(store.find(bulkId)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            hearingsFound();
            when(hearings.hearing(eq(H1), any())).thenReturn(Optional.of(
                    new HearingFacts(H1, COURT, List.of(DAY.plusDays(1)), List.of(CASE1), Set.of())));

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H2, H1))))
                    .isInstanceOfSatisfying(HearingCheckRefusedException.class, refused -> {
                        assertThat(refused.getCode()).isEqualTo("HEARING_NOT_ON_DATE");
                        assertThat(refused.getHearingIds()).containsExactly(H1);
                    });
            verify(store, never()).take(any());
        }
    }

    @Nested
    @DisplayName("Bulk business type, read fresh from listing (FR-009, FR-010)")
    class BusinessType {

        private UUID readyToSubmit() {
            final UUID bulkId = UUID.randomUUID();
            when(store.find(bulkId)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            hearingsFound();
            when(store.take(any())).thenReturn(Optional.of(new SubmitResult.Accepted(bulkId, 2, List.of())));
            return bulkId;
        }

        @Test
        void submit_should_read_the_bulk_types_and_list_each_once_at_the_court_on_the_date_as_the_submitter() {
            final UUID bulkId = readyToSubmit();

            service.submit(CALLER, submission(bulkId, List.of(H1, H2)));

            verify(businessTypes).current(CALLER);
            verify(listings, times(1)).listed(OU_CODE, DAY, ENF, CALLER);
            verify(listings, times(1)).listed(OU_CODE, DAY, ENF_AUTO, CALLER);
            verify(store).take(any());
        }

        @Test
        void submit_of_hearings_each_confirmed_by_a_different_type_should_be_accepted() {
            final UUID bulkId = readyToSubmit();
            when(listings.listed(eq(OU_CODE), eq(DAY), eq(ENF), any())).thenReturn(new ListedHearings(Set.of(H1), false));
            when(listings.listed(eq(OU_CODE), eq(DAY), eq(ENF_AUTO), any()))
                    .thenReturn(new ListedHearings(Set.of(H2), false));

            assertThat(service.submit(CALLER, submission(bulkId, List.of(H1, H2))).takenCount()).isEqualTo(2);
        }

        @Test
        void submit_of_hearings_no_bulk_type_lists_should_name_each_in_request_order_and_take_nothing() {
            final UUID bulkId = readyToSubmit();
            when(listings.listed(eq(OU_CODE), eq(DAY), eq(ENF), any())).thenReturn(new ListedHearings(Set.of(), false));

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H2, H1))))
                    .isInstanceOfSatisfying(HearingCheckRefusedException.class, refused -> {
                        assertThat(refused.getCode()).isEqualTo("HEARING_NOT_BULK_BUSINESS_TYPE");
                        assertThat(refused.getHearingIds()).containsExactly(H2, H1);
                    });
            verify(store, never()).take(any());
        }

        @Test
        void submit_with_a_hearing_missing_from_a_truncated_answer_should_be_too_many_results() {
            final UUID bulkId = readyToSubmit();
            when(listings.listed(eq(OU_CODE), eq(DAY), eq(ENF), any())).thenReturn(new ListedHearings(Set.of(H1), false));
            when(listings.listed(eq(OU_CODE), eq(DAY), eq(ENF_AUTO), any()))
                    .thenReturn(new ListedHearings(Set.of(), true));

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1, H2))))
                    .isInstanceOf(TooManyResultsException.class);
            verify(store, never()).take(any());
        }

        @Test
        void submit_with_every_hearing_confirmed_despite_a_truncated_answer_should_be_accepted() {
            final UUID bulkId = readyToSubmit();
            when(listings.listed(eq(OU_CODE), eq(DAY), eq(ENF), any())).thenReturn(new ListedHearings(Set.of(H1, H2), true));

            assertThat(service.submit(CALLER, submission(bulkId, List.of(H1, H2))).takenCount()).isEqualTo(2);
        }

        @Test
        void submit_when_no_type_is_bulk_should_be_dependency_failed_with_no_listing_read() {
            final UUID bulkId = readyToSubmit();
            when(businessTypes.current(any())).thenReturn(Set.of());

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1))))
                    .isInstanceOfSatisfying(CpDependencyException.class, failed -> {
                        assertThat(failed.getKind()).isEqualTo(CpDependencyException.Kind.BAD_RESPONSE);
                        assertThat(failed.getDependency()).isEqualTo("referencedata");
                    });
            verifyNoInteractions(listings);
            verify(store, never()).take(any());
        }

        @Test
        void submit_when_the_bulk_types_cannot_be_read_should_pass_the_failure_on() {
            final UUID bulkId = readyToSubmit();
            when(businessTypes.current(any())).thenThrow(new CpDependencyException("referencedata",
                    CpDependencyException.Kind.UNAVAILABLE, 503, "reference data is unavailable"));

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1))))
                    .isInstanceOfSatisfying(CpDependencyException.class,
                        failed -> assertThat(failed.getKind()).isEqualTo(CpDependencyException.Kind.UNAVAILABLE));
            verifyNoInteractions(listings);
            verify(store, never()).take(any());
        }

        @Test
        void submit_when_listing_fails_should_pass_the_failure_on_and_take_nothing() {
            final UUID bulkId = readyToSubmit();
            when(listings.listed(eq(OU_CODE), eq(DAY), eq(ENF_AUTO), any())).thenThrow(new CpDependencyException(
                    "listing", CpDependencyException.Kind.ACCESS_DENIED, 403, "listing refused the user"));

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1))))
                    .isInstanceOfSatisfying(CpDependencyException.class,
                        failed -> assertThat(failed.getDependency()).isEqualTo("listing"));
            verify(store, never()).take(any());
        }

        @Test
        void submit_should_list_a_type_newly_marked_bulk_and_accept_hearings_in_its_sessions() {
            final UUID bulkId = readyToSubmit();
            when(businessTypes.current(any())).thenReturn(Set.of(ENF, ENF_AUTO, "ENF_NEW"));
            when(listings.listed(eq(OU_CODE), eq(DAY), eq(ENF), any())).thenReturn(new ListedHearings(Set.of(), false));
            when(listings.listed(eq(OU_CODE), eq(DAY), eq("ENF_NEW"), any()))
                    .thenReturn(new ListedHearings(Set.of(H1, H2), false));

            assertThat(service.submit(CALLER, submission(bulkId, List.of(H1, H2))).takenCount()).isEqualTo(2);
            verify(listings).listed(OU_CODE, DAY, "ENF_NEW", CALLER);
        }
    }

    @Nested
    @DisplayName("The template, step 10, after the telemetry reference and the business type (FR-012 to FR-019)")
    class Template {

        private UUID readyToSubmit(final UUID bulkId) {
            when(store.find(bulkId)).thenReturn(Optional.empty());
            when(profiles.profile(CALLER)).thenReturn(CLERK);
            hearingsFound();
            when(store.take(any())).thenReturn(Optional.of(new SubmitResult.Accepted(bulkId, 2, List.of())));
            return bulkId;
        }

        @Test
        void submit_should_check_the_template_after_listing_and_before_the_take_with_the_mode_and_bulk_id() {
            final UUID bulkId = readyToSubmit(UUID.randomUUID());
            final Submission submission = submission(bulkId, List.of(H1, H2));

            service.submit(CALLER, submission);

            final InOrder order = inOrder(listings, templates, store);
            order.verify(listings).listed(OU_CODE, DAY, ENF_AUTO, CALLER);
            order.verify(templates).check(submission.template(), DAY, TemplateValidationMode.LOG_ONLY, bulkId, CALLER);
            order.verify(store).take(any());
        }

        @Test
        void submit_of_a_withheld_bulk_id_should_check_the_template_under_the_telemetry_reference() {
            readyToSubmit(DEFENDANT);

            service.submit(CALLER, submission(DEFENDANT, List.of(H1)));

            final ArgumentCaptor<NewBatch> taken = ArgumentCaptor.forClass(NewBatch.class);
            verify(store).take(taken.capture());
            final UUID reference = taken.getValue().batchRef();
            assertThat(reference).isNotNull();
            verify(templates).check(List.of(wdn()), DAY, TemplateValidationMode.LOG_ONLY, reference, CALLER);
        }

        @Test
        void submit_whose_template_is_refused_should_pass_the_refusal_on_and_take_nothing() {
            final UUID bulkId = readyToSubmit(UUID.randomUUID());
            final TemplateRefusedException refused = new TemplateRefusedException(
                    TemplateRefusedException.Code.TEMPLATE_INVALID, List.of(new TemplateProblem(0,
                    TemplateCheck.NOT_BULK_RESULT, "resultDefinitionId", null, null, DAY)));
            doThrow(refused).when(templates).check(any(), any(), any(), any(), any());

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1, H2)))).isSameAs(refused);
            verify(store, never()).take(any());
        }

        @Test
        void submit_refused_by_a_hearing_check_should_not_check_the_template() {
            final UUID bulkId = readyToSubmit(UUID.randomUUID());
            when(listings.listed(eq(OU_CODE), eq(DAY), eq(ENF), any())).thenReturn(new ListedHearings(Set.of(), false));

            assertThatThrownBy(() -> service.submit(CALLER, submission(bulkId, List.of(H1, H2))))
                    .isInstanceOf(HearingCheckRefusedException.class);
            verifyNoInteractions(templates);
        }
    }
}

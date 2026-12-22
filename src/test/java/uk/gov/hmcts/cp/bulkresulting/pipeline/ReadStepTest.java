package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.BULK;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.C1;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.COURT;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D1;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D2;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.DAY;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.HEARING;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.SUBMITTER;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.AccessRecheck;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DraftOwners;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingQueries;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;

@ExtendWith(MockitoExtension.class)
class ReadStepTest {

    private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    private static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000002");
    private static final UUID CLERK = UUID.fromString("99999999-9999-4999-8999-999999999991");
    private static final ReadTargets TARGETS = new ReadTargets(List.of(new ReadTargets.CaseTargets(C1, List.of(
            new ReadTargets.DefendantTargets(D1, D1, List.of(O1)),
            new ReadTargets.DefendantTargets(D2, null, List.of(O2))))));
    private static final ReadTargets NO_OFFENCE = new ReadTargets(List.of(new ReadTargets.CaseTargets(C1,
            List.of(new ReadTargets.DefendantTargets(D1, null, List.of())))));
    private static final String READ = "step=read";
    private static final String HEARING_DETAIL = "step=read;dependency=hearing;";
    private static final String USERSGROUPS_DETAIL = "step=read;dependency=usersgroups;";

    @Mock
    private HearingQueries queries;
    @Mock
    private DraftOwners owners;
    @Mock
    private AccessRecheck recheck;

    private ReadStep step;

    @BeforeEach
    void setUp() {
        step = new ReadStep(queries, owners, recheck);
        lenient().when(recheck.recheck(SUBMITTER)).thenReturn(new QueryResult.Ok<>(AccessRecheck.Verdict.PASSED));
    }

    private static PipelineRow row() {
        return PipelineFixtures.row(null, null, List.of(), null, 0, false);
    }

    private static HearingRead hearing(final List<HearingRead.Day> days, final boolean hearingShared,
                                       final UUID court, final boolean application, final ReadTargets targets) {
        return new HearingRead(court, days, hearingShared, application, targets);
    }

    private static HearingRead eligible() {
        return hearing(List.of(new HearingRead.Day(DAY, false)), false, COURT, false, TARGETS);
    }

    private static HearingRead sharedDay() {
        return hearing(List.of(new HearingRead.Day(DAY, true)), false, COURT, false, TARGETS);
    }

    private void hearingIs(final HearingRead read) {
        when(queries.hearing(HEARING, SUBMITTER)).thenReturn(new QueryResult.Ok<>(read));
    }

    private void shareLinesAre(final ShareLine... lines) {
        when(queries.shareResult(HEARING, DAY, SUBMITTER)).thenReturn(new QueryResult.Ok<>(List.of(lines)));
    }

    private void draftIs(final HearingDraft draft) {
        when(queries.draft(HEARING, DAY, SUBMITTER)).thenReturn(new QueryResult.Ok<>(draft));
    }

    @Nested
    @DisplayName("A shared day (US3 scenario 1; FR-020)")
    class SharedDay {

        @Test
        void read_with_every_offence_shared_and_one_of_this_batchs_lines_should_be_success() {
            hearingIs(sharedDay());
            shareLinesAre(new ShareLine(ResultLineIds.lineId(BULK, HEARING, O1, 1), O1, DAY, CLERK),
                    new ShareLine(UUID.randomUUID(), O2, DAY, CLERK));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.Succeeded(DAY));
            verify(queries, never()).draft(any(), any(), any());
        }

        @Test
        void read_with_another_sharers_line_first_should_be_success_on_this_batchs_date() {
            final UUID otherClerk = UUID.randomUUID();
            hearingIs(sharedDay());
            shareLinesAre(new ShareLine(UUID.randomUUID(), O2, DAY.minusDays(1), otherClerk),
                    new ShareLine(ResultLineIds.lineId(BULK, HEARING, O1, 1), O1, DAY, CLERK));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.Succeeded(DAY));
        }

        @Test
        void read_with_several_of_this_batchs_lines_should_be_success_on_the_latest_of_them() {
            hearingIs(sharedDay());
            shareLinesAre(new ShareLine(ResultLineIds.lineId(BULK, HEARING, O1, 1), O1, DAY.minusDays(2), CLERK),
                    new ShareLine(ResultLineIds.lineId(BULK, HEARING, O2, 1), O2, DAY, CLERK),
                    new ShareLine(ResultLineIds.lineId(BULK, HEARING, O1, 2), O1, DAY.minusDays(3), CLERK),
                    new ShareLine(UUID.randomUUID(), O2, DAY.plusDays(1), UUID.randomUUID()));

            assertThat(step.read(row())).as("neither the first, the last, the earliest nor another sharer's later one")
                    .isEqualTo(new ReadDecision.Succeeded(DAY));
        }

        @Test
        void read_with_this_batchs_line_dated_before_another_sharers_should_be_success_on_this_batchs_date() {
            hearingIs(sharedDay());
            shareLinesAre(new ShareLine(ResultLineIds.lineId(BULK, HEARING, O1, 1), O1, DAY.minusDays(1), CLERK),
                    new ShareLine(UUID.randomUUID(), O2, DAY, UUID.randomUUID()));

            final ReadDecision decision = step.read(row());

            assertThat(decision).isInstanceOf(ReadDecision.Succeeded.class);
            assertThat(((ReadDecision.Succeeded) decision).sharedOn()).as("this batch's own latest date")
                    .isEqualTo(DAY.minusDays(1));
        }

        @Test
        void read_with_every_offence_shared_by_others_should_be_shared_elsewhere_with_sharer_and_date() {
            hearingIs(sharedDay());
            shareLinesAre(new ShareLine(UUID.randomUUID(), O1, DAY.minusDays(1), CLERK),
                    new ShareLine(UUID.randomUUID(), O2, DAY, null));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.SharedElsewhere(CLERK, DAY));
        }

        @Test
        void read_with_a_line_id_of_a_template_index_past_the_template_should_not_be_this_batchs() {
            hearingIs(sharedDay());
            shareLinesAre(new ShareLine(ResultLineIds.lineId(BULK, HEARING, O1, 2), O1, DAY, CLERK),
                    new ShareLine(UUID.randomUUID(), O2, DAY, CLERK));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.SharedElsewhere(CLERK, DAY));
        }

        @Test
        void read_with_some_offences_shared_should_be_not_eligible_partly_shared() {
            hearingIs(sharedDay());
            shareLinesAre(new ShareLine(UUID.randomUUID(), O1, DAY, CLERK));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.Settled(FinalOutcome.PARTLY_SHARED, READ));
            verify(queries, never()).draft(any(), any(), any());
        }

        @Test
        void read_with_the_flag_set_and_no_shared_line_should_back_off() {
            hearingIs(sharedDay());
            shareLinesAre();

            assertThat(step.read(row())).isEqualTo(
                    new ReadDecision.BackOff(HEARING_DETAIL + "failure=shared-flag-without-lines", true));
            verify(queries, never()).draft(any(), any(), any());
        }

        @Test
        void read_with_the_hearing_level_flag_on_a_single_day_hearing_should_read_the_share_result() {
            hearingIs(hearing(List.of(new HearingRead.Day(DAY, false)), true, COURT, false, TARGETS));
            shareLinesAre(new ShareLine(UUID.randomUUID(), O1, DAY, CLERK),
                    new ShareLine(UUID.randomUUID(), O2, DAY, CLERK));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.SharedElsewhere(CLERK, DAY));
        }

        @Test
        void read_with_the_hearing_level_flag_on_a_hearing_on_another_date_should_be_wrong_date() {
            hearingIs(hearing(List.of(new HearingRead.Day(DAY.plusDays(1), false)), true, COURT, false, TARGETS));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.Settled(FinalOutcome.WRONG_DATE, READ));
            verify(queries, never()).shareResult(any(), any(), any());
        }

        @Test
        void read_with_the_hearing_level_flag_and_no_day_should_be_wrong_date() {
            hearingIs(hearing(List.of(), true, COURT, false, TARGETS));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.Settled(FinalOutcome.WRONG_DATE, READ));
            verify(queries, never()).shareResult(any(), any(), any());
        }

        @Test
        void read_of_a_shared_day_should_be_decided_by_the_shared_day_rule_before_any_check() {
            hearingIs(hearing(List.of(new HearingRead.Day(DAY, true)), false, UUID.randomUUID(), true, TARGETS));
            shareLinesAre(new ShareLine(UUID.randomUUID(), O1, DAY, CLERK),
                    new ShareLine(UUID.randomUUID(), O2, DAY, CLERK));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.SharedElsewhere(CLERK, DAY));
        }

        @Test
        void read_with_the_batchs_own_day_flagged_on_a_multi_day_hearing_should_read_the_share_result() {
            hearingIs(hearing(List.of(new HearingRead.Day(DAY.minusDays(1), false), new HearingRead.Day(DAY, true)),
                    false, COURT, false, TARGETS));
            shareLinesAre(new ShareLine(UUID.randomUUID(), O1, DAY, CLERK),
                    new ShareLine(UUID.randomUUID(), O2, DAY, CLERK));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.SharedElsewhere(CLERK, DAY));
        }

        @Test
        void read_with_another_days_flag_set_should_not_read_the_share_result() {
            hearingIs(hearing(List.of(new HearingRead.Day(DAY.minusDays(1), true), new HearingRead.Day(DAY, false)),
                    false, COURT, false, TARGETS));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.Settled(FinalOutcome.MULTI_DAY, READ));
            verify(queries, never()).shareResult(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("Eligibility checks, first failing wins (US3 scenario 2; FR-019a)")
    class Checks {

        static Stream<Arguments> ineligible() {
            final List<HearingRead.Day> today = List.of(new HearingRead.Day(DAY, false));
            return Stream.of(
                    Arguments.of(hearing(List.of(new HearingRead.Day(DAY, false), new HearingRead.Day(DAY.plusDays(1),
                            false)), false, UUID.randomUUID(), true, NO_OFFENCE), FinalOutcome.MULTI_DAY),
                    Arguments.of(hearing(List.of(new HearingRead.Day(DAY.plusDays(1), false)), false,
                            UUID.randomUUID(), true, NO_OFFENCE), FinalOutcome.WRONG_DATE),
                    Arguments.of(hearing(List.of(), false, COURT, false, TARGETS), FinalOutcome.WRONG_DATE),
                    Arguments.of(hearing(today, false, UUID.randomUUID(), true, NO_OFFENCE), FinalOutcome.WRONG_COURT),
                    Arguments.of(hearing(today, false, COURT, true, NO_OFFENCE), FinalOutcome.HAS_APPLICATION),
                    Arguments.of(hearing(today, false, COURT, false, NO_OFFENCE), FinalOutcome.NO_OFFENCES),
                    Arguments.of(hearing(today, false, COURT, false, new ReadTargets(List.of())),
                            FinalOutcome.NO_OFFENCES));
        }

        @ParameterizedTest
        @MethodSource("ineligible")
        void read_of_an_ineligible_hearing_should_settle_with_the_first_failing_code(final HearingRead read,
                                                                                    final FinalOutcome code) {
            hearingIs(read);

            assertThat(step.read(row())).isEqualTo(new ReadDecision.Settled(code, READ));
            verify(queries, never()).draft(any(), any(), any());
            verify(queries, never()).shareResult(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("The draft (US3 scenario 3; FR-021)")
    class Draft {

        @Test
        void read_with_no_draft_should_record_read_at_version_0_with_the_ids_read() {
            hearingIs(eligible());
            draftIs(new HearingDraft.None(0));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.Recorded(0, TARGETS));
            verify(queries, never()).shareResult(any(), any(), any());
        }

        @Test
        void read_with_an_empty_draft_should_record_read_at_its_version_without_reading_the_record() {
            // A clerk deleted bulk's results: no draft, but a save must follow the day's last version.
            hearingIs(eligible());
            draftIs(new HearingDraft.None(4));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.Recorded(4, TARGETS));
            verifyNoInteractions(owners);
        }

        @Test
        void read_with_bulks_own_leftover_draft_should_record_read_at_its_version() {
            hearingIs(eligible());
            draftIs(new HearingDraft.Versioned(3));
            when(owners.versionWritten(HEARING, DAY)).thenReturn(Optional.of(3));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.Recorded(3, TARGETS));
        }

        @Test
        void read_with_a_draft_at_another_version_than_bulk_wrote_should_be_draft_in_progress() {
            hearingIs(eligible());
            draftIs(new HearingDraft.Versioned(3));
            when(owners.versionWritten(HEARING, DAY)).thenReturn(Optional.of(2));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.Settled(FinalOutcome.DRAFT_IN_PROGRESS, null));
        }

        @Test
        void read_with_someone_elses_draft_should_be_draft_in_progress() {
            hearingIs(eligible());
            draftIs(new HearingDraft.Versioned(1));
            when(owners.versionWritten(HEARING, DAY)).thenReturn(Optional.empty());

            assertThat(step.read(row())).isEqualTo(new ReadDecision.Settled(FinalOutcome.DRAFT_IN_PROGRESS, null));
        }

        @Test
        void read_with_the_compressed_form_should_be_draft_in_progress_without_reading_the_record() {
            hearingIs(eligible());
            draftIs(new HearingDraft.NotBulks());

            assertThat(step.read(row())).isEqualTo(new ReadDecision.Settled(FinalOutcome.DRAFT_IN_PROGRESS, null));
            verifyNoInteractions(owners);
        }
    }

    @Nested
    @DisplayName("Query results (FR-034, query column; US3 scenario 6)")
    class Results {

        static Stream<Arguments> failures() {
            return Stream.of(
                    Arguments.of(new QueryResult.Refused<>(403),
                            new ReadDecision.Settled(FinalOutcome.NOT_PERMITTED, HEARING_DETAIL + "status=403")),
                    Arguments.of(new QueryResult.Refused<>(401),
                            new ReadDecision.Settled(FinalOutcome.NOT_PERMITTED, HEARING_DETAIL + "status=401")),
                    Arguments.of(new QueryResult.Unavailable<>("status=503"),
                            new ReadDecision.BackOff(HEARING_DETAIL + "status=503", true)),
                    Arguments.of(new QueryResult.Unavailable<>("failure=timeout"),
                            new ReadDecision.BackOff(HEARING_DETAIL + "failure=timeout", true)),
                    Arguments.of(new QueryResult.Rejected<>(404),
                            new ReadDecision.Settled(FinalOutcome.REQUEST_REJECTED, HEARING_DETAIL + "status=404")),
                    Arguments.of(new QueryResult.Unreadable<>(), new ReadDecision.Settled(
                            FinalOutcome.UNREADABLE_RESPONSE, HEARING_DETAIL + "failure=unreadable")));
        }

        @ParameterizedTest
        @MethodSource("failures")
        void read_with_get_hearing_failing_should_decide_by_the_query_column(final QueryResult<HearingRead> result,
                                                                            final ReadDecision expected) {
            when(queries.hearing(HEARING, SUBMITTER)).thenReturn(result);

            assertThat(step.read(row())).isEqualTo(expected);
            verify(queries, never()).draft(any(), any(), any());
        }

        @ParameterizedTest
        @MethodSource("failures")
        void read_with_the_share_result_failing_should_decide_by_the_query_column(
                final QueryResult<List<ShareLine>> result, final ReadDecision expected) {
            hearingIs(sharedDay());
            when(queries.shareResult(HEARING, DAY, SUBMITTER)).thenReturn(result);

            assertThat(step.read(row())).isEqualTo(expected);
        }

        @ParameterizedTest
        @MethodSource("failures")
        void read_with_the_draft_failing_should_decide_by_the_query_column(final QueryResult<HearingDraft> result,
                                                                          final ReadDecision expected) {
            hearingIs(eligible());
            when(queries.draft(HEARING, DAY, SUBMITTER)).thenReturn(result);

            assertThat(step.read(row())).isEqualTo(expected);
            verifyNoInteractions(owners);
        }
    }

    @Test
    void read_should_ask_hearing_as_the_submitter_for_the_batchs_day() {
        hearingIs(eligible());
        draftIs(new HearingDraft.None(0));

        step.read(row());

        verify(queries).hearing(HEARING, SUBMITTER);
        verify(queries).draft(HEARING, DAY, SUBMITTER);
    }

    @Nested
    @DisplayName("The access re-check before the read (FR-018, FR-018a; US3 scenarios 4 and 5)")
    class Recheck {

        @Test
        void read_should_recheck_the_submitter_before_any_hearing_query() {
            hearingIs(eligible());
            draftIs(new HearingDraft.None(0));

            assertThat(step.read(row())).isEqualTo(new ReadDecision.Recorded(0, TARGETS));

            final InOrder order = inOrder(recheck, queries);
            order.verify(recheck).recheck(SUBMITTER);
            order.verify(queries).hearing(HEARING, SUBMITTER);
        }

        @Test
        void read_of_a_row_whose_recheck_passed_before_should_not_recheck_again() {
            final PipelineRow passed = PipelineFixtures.row(null, null, List.of(), null, 1, false, true);
            when(queries.hearing(HEARING, SUBMITTER)).thenReturn(new QueryResult.Unavailable<>("status=503"));

            assertThat(step.read(passed)).isEqualTo(new ReadDecision.BackOff(HEARING_DETAIL + "status=503", true));
            verify(recheck, never()).recheck(any());
        }

        @Test
        void read_with_the_permission_gone_should_be_permission_withdrawn_with_no_hearing_query() {
            when(recheck.recheck(SUBMITTER)).thenReturn(new QueryResult.Ok<>(AccessRecheck.Verdict.WITHDRAWN));

            assertThat(step.read(row())).isEqualTo(
                    new ReadDecision.PermissionWithdrawn(USERSGROUPS_DETAIL + "failure=permission-withdrawn"));
            verifyNoInteractions(queries, owners);
        }

        static Stream<Arguments> failures() {
            return Stream.of(
                    Arguments.of(new QueryResult.Refused<>(403),
                            new ReadDecision.Settled(FinalOutcome.NOT_PERMITTED, USERSGROUPS_DETAIL + "status=403")),
                    Arguments.of(new QueryResult.Unavailable<>("status=503"),
                            new ReadDecision.BackOff(USERSGROUPS_DETAIL + "status=503", false)),
                    Arguments.of(new QueryResult.Unavailable<>("failure=connection-refused"),
                            new ReadDecision.BackOff(USERSGROUPS_DETAIL + "failure=connection-refused", false)),
                    Arguments.of(new QueryResult.Rejected<>(404),
                            new ReadDecision.Settled(FinalOutcome.REQUEST_REJECTED, USERSGROUPS_DETAIL + "status=404")),
                    Arguments.of(new QueryResult.Unreadable<>(), new ReadDecision.Settled(
                            FinalOutcome.UNREADABLE_RESPONSE, USERSGROUPS_DETAIL + "failure=unreadable")));
        }

        @ParameterizedTest
        @MethodSource("failures")
        void read_with_the_recheck_failing_should_decide_by_the_query_column_and_read_nothing(
                final QueryResult<AccessRecheck.Verdict> result, final ReadDecision expected) {
            when(recheck.recheck(SUBMITTER)).thenReturn(result);

            assertThat(step.read(row())).isEqualTo(expected);
            verifyNoInteractions(queries, owners);
        }
    }
}

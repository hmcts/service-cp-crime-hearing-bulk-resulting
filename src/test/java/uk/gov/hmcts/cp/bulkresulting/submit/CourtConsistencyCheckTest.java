package uk.gov.hmcts.cp.bulkresulting.submit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.cp.bulkresulting.submit.CourtConsistencyCheck.Failure;
import uk.gov.hmcts.cp.bulkresulting.submit.CourtConsistencyCheck.Refusal;

@DisplayName("Court consistency of the hearings read at submit (003 FR-008, US2 sc 1, 2, 4, 7)")
class CourtConsistencyCheckTest {

    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID OTHER_COURT = UUID.fromString("11111111-1111-4111-8111-999999999999");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final UUID H1 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final UUID H2 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000002");
    private static final UUID H3 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000003");
    private static final UUID H4 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000004");

    private static Optional<HearingFacts> at(final UUID hearingId, final UUID court, final LocalDate... days) {
        return Optional.of(new HearingFacts(hearingId, court, List.of(days), List.of(), Set.of()));
    }

    private static Optional<Refusal> judge(final List<UUID> ids, final List<Optional<HearingFacts>> read) {
        return CourtConsistencyCheck.judge(COURT, DAY, ids, read);
    }

    @Nested
    @DisplayName("Passes")
    class Passes {

        @Test
        void judge_of_hearings_at_the_court_on_the_date_should_refuse_nothing() {
            assertThat(judge(List.of(H1, H2), List.of(at(H1, COURT, DAY), at(H2, COURT, DAY)))).isEmpty();
        }

        @Test
        void judge_of_a_hearing_with_another_day_as_well_as_the_date_should_refuse_nothing() {
            assertThat(judge(List.of(H1), List.of(at(H1, COURT, DAY.minusDays(1), DAY, DAY.plusDays(1))))).isEmpty();
        }
    }

    @Nested
    @DisplayName("Each check alone")
    class EachCheck {

        @Test
        void judge_of_a_hearing_not_returned_should_be_hearing_not_found_naming_it() {
            assertThat(judge(List.of(H1, H2), List.of(at(H1, COURT, DAY), Optional.empty())))
                    .contains(new Refusal(Failure.HEARING_NOT_FOUND, List.of(H2)));
        }

        @Test
        void judge_of_a_hearing_at_another_court_should_be_hearing_not_at_court_naming_it() {
            assertThat(judge(List.of(H1, H2), List.of(at(H1, OTHER_COURT, DAY), at(H2, COURT, DAY))))
                    .contains(new Refusal(Failure.HEARING_NOT_AT_COURT, List.of(H1)));
        }

        @Test
        void judge_of_a_hearing_with_no_day_on_the_date_should_be_hearing_not_on_date_naming_it() {
            assertThat(judge(List.of(H1, H2), List.of(at(H1, COURT, DAY), at(H2, COURT, DAY.plusDays(1)))))
                    .contains(new Refusal(Failure.HEARING_NOT_ON_DATE, List.of(H2)));
        }

        @Test
        void judge_of_a_hearing_with_no_hearing_day_at_all_should_be_hearing_not_on_date() {
            assertThat(judge(List.of(H1), List.of(at(H1, COURT))))
                    .contains(new Refusal(Failure.HEARING_NOT_ON_DATE, List.of(H1)));
        }

        @Test
        void judge_of_a_future_date_the_hearing_does_not_sit_on_should_be_hearing_not_on_date_not_a_date_refusal() {
            final LocalDate future = DAY.plusYears(1);

            assertThat(CourtConsistencyCheck.judge(COURT, future, List.of(H1), List.of(at(H1, COURT, DAY))))
                    .contains(new Refusal(Failure.HEARING_NOT_ON_DATE, List.of(H1)));
        }
    }

    @Nested
    @DisplayName("Order: the first check any hearing fails decides, naming every hearing failing it")
    class Order {

        @Test
        void judge_of_one_not_found_and_one_at_another_court_should_name_only_the_not_found() {
            assertThat(judge(List.of(H1, H2), List.of(at(H1, OTHER_COURT, DAY), Optional.empty())))
                    .contains(new Refusal(Failure.HEARING_NOT_FOUND, List.of(H2)));
        }

        @Test
        void judge_of_one_at_another_court_and_one_off_the_date_should_name_only_the_court_failure() {
            assertThat(judge(List.of(H1, H2), List.of(at(H1, COURT, DAY.plusDays(1)), at(H2, OTHER_COURT, DAY))))
                    .contains(new Refusal(Failure.HEARING_NOT_AT_COURT, List.of(H2)));
        }

        @Test
        void judge_should_name_every_hearing_failing_the_deciding_check_in_request_order() {
            final List<UUID> ids = List.of(H4, H2, H3, H1);

            assertThat(judge(ids, List.of(at(H4, OTHER_COURT, DAY), at(H2, COURT, DAY.plusDays(2)),
                    at(H3, OTHER_COURT, DAY.plusDays(3)), at(H1, COURT, DAY))))
                    .contains(new Refusal(Failure.HEARING_NOT_AT_COURT, List.of(H4, H3)));
        }

        @Test
        void judge_should_name_every_hearing_not_found_in_request_order() {
            assertThat(judge(List.of(H3, H1, H2), List.of(Optional.empty(), at(H1, COURT, DAY), Optional.empty())))
                    .contains(new Refusal(Failure.HEARING_NOT_FOUND, List.of(H3, H2)));
        }

        @Test
        void judge_should_name_a_hearing_at_another_court_and_off_the_date_under_the_court_check_only() {
            assertThat(judge(List.of(H1, H2), List.of(at(H1, OTHER_COURT, DAY.plusDays(1)),
                    at(H2, COURT, DAY.plusDays(1)))))
                    .contains(new Refusal(Failure.HEARING_NOT_AT_COURT, List.of(H1)));
        }
    }
}

package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class SharedDayRuleTest {

    private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    private static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000002");
    private static final UUID NOT_READ = UUID.fromString("f0000000-0000-4000-8000-000000000009");
    private static final UUID BULK_LINE = UUID.fromString("10000000-0000-4000-8000-000000000001");
    private static final UUID CLERK = UUID.fromString("99999999-9999-4999-8999-999999999991");
    private static final UUID OTHER_CLERK = UUID.fromString("99999999-9999-4999-8999-999999999992");
    private static final LocalDate MONDAY = LocalDate.of(2026, 11, 30);
    private static final LocalDate TUESDAY = LocalDate.of(2026, 12, 1);
    private static final Set<UUID> TARGETS = Set.of(O1, O2);
    private static final Predicate<ShareLine> BULKS = line -> BULK_LINE.equals(line.resultLineId());

    private static ShareLine line(final UUID offence, final LocalDate shared, final UUID sharer) {
        return new ShareLine(UUID.randomUUID(), offence, shared, sharer);
    }

    @Nested
    @DisplayName("Shared: every target offence has a shared line")
    class Shared {

        @Test
        void judge_with_one_of_this_batchs_lines_and_a_clerks_should_be_this_batchs() {
            final List<ShareLine> lines = List.of(new ShareLine(BULK_LINE, O1, TUESDAY, CLERK),
                    line(O2, TUESDAY, OTHER_CLERK));

            assertThat(SharedDayRule.judge(lines, TARGETS, BULKS))
                    .isEqualTo(new SharedDayRule.Shared(true, CLERK, TUESDAY, TUESDAY));
        }

        @Test
        void judge_with_another_sharers_line_first_should_keep_the_first_sharer_for_shared_elsewhere() {
            final List<ShareLine> lines = List.of(line(O1, MONDAY, OTHER_CLERK),
                    new ShareLine(BULK_LINE, O2, TUESDAY, CLERK));

            final SharedDayRule.Answer answer = SharedDayRule.judge(lines, TARGETS, BULKS);

            assertThat(answer).isEqualTo(new SharedDayRule.Shared(true, OTHER_CLERK, TUESDAY, TUESDAY));
        }

        @Test
        void judge_with_several_of_this_batchs_lines_should_give_success_the_latest_of_them_not_first_or_last() {
            final LocalDate wednesday = TUESDAY.plusDays(1);
            final LocalDate sunday = MONDAY.minusDays(1);
            final UUID first = UUID.randomUUID();
            final UUID middle = UUID.randomUUID();
            final UUID last = UUID.randomUUID();
            final List<ShareLine> lines = List.of(new ShareLine(first, O1, MONDAY, CLERK),
                    new ShareLine(middle, O2, TUESDAY, CLERK), new ShareLine(last, O1, sunday, CLERK),
                    line(O2, wednesday, OTHER_CLERK));

            final SharedDayRule.Shared answer = (SharedDayRule.Shared) SharedDayRule.judge(lines, TARGETS,
                    line -> Set.of(first, middle, last).contains(line.resultLineId()));

            assertThat(answer.successSharedOn()).as("the latest of this batch's lines, neither the first, the last,"
                    + " the earliest nor another sharer's later one").isEqualTo(TUESDAY);
            assertThat(answer.sharedOn()).as("SHARED_ELSEWHERE's date: the latest of every line").isEqualTo(wednesday);
        }

        @Test
        void judge_with_this_batchs_line_dated_before_another_sharers_should_give_success_its_own_date() {
            final List<ShareLine> lines = List.of(line(O1, TUESDAY, CLERK), new ShareLine(BULK_LINE, O2, MONDAY, null));

            final SharedDayRule.Shared answer = (SharedDayRule.Shared) SharedDayRule.judge(lines, TARGETS, BULKS);

            assertThat(answer).isEqualTo(new SharedDayRule.Shared(true, CLERK, TUESDAY, MONDAY));
            assertThat(answer.successSharedOn()).as("the latest of this batch's own lines").isEqualTo(MONDAY);
        }

        @Test
        void judge_with_none_of_this_batchs_lines_should_name_the_first_sharer_and_the_latest_date() {
            final List<ShareLine> lines = List.of(line(O1, MONDAY, CLERK), line(O2, TUESDAY, OTHER_CLERK));

            assertThat(SharedDayRule.judge(lines, TARGETS, BULKS))
                    .isEqualTo(new SharedDayRule.Shared(false, CLERK, TUESDAY, null));
        }

        @Test
        void judge_with_no_sharer_given_should_leave_it_null() {
            final List<ShareLine> lines = List.of(line(O1, MONDAY, null), line(O2, MONDAY, CLERK));

            assertThat(SharedDayRule.judge(lines, TARGETS, BULKS))
                    .isEqualTo(new SharedDayRule.Shared(false, null, MONDAY, null));
        }

        @Test
        void judge_should_ignore_this_batchs_line_on_an_offence_not_read() {
            final List<ShareLine> lines = List.of(line(O1, MONDAY, CLERK), line(O2, MONDAY, CLERK),
                    new ShareLine(BULK_LINE, NOT_READ, TUESDAY, OTHER_CLERK));

            assertThat(SharedDayRule.judge(lines, TARGETS, BULKS))
                    .isEqualTo(new SharedDayRule.Shared(false, CLERK, MONDAY, null));
        }
    }

    @Nested
    @DisplayName("Partly shared and not shared")
    class NotFully {

        @Test
        void judge_with_some_target_offences_shared_should_be_partly_shared() {
            final List<ShareLine> lines = List.of(line(O1, TUESDAY, CLERK), line(O2, null, null));

            assertThat(SharedDayRule.judge(lines, TARGETS, BULKS)).isEqualTo(new SharedDayRule.PartlyShared());
        }

        @Test
        void judge_with_only_an_offence_not_read_shared_should_be_not_shared() {
            final List<ShareLine> lines = List.of(line(NOT_READ, TUESDAY, CLERK), line(O1, null, null));

            assertThat(SharedDayRule.judge(lines, TARGETS, BULKS)).isEqualTo(new SharedDayRule.NotShared());
        }

        @Test
        void judge_with_no_lines_should_be_not_shared() {
            assertThat(SharedDayRule.judge(List.of(), TARGETS, BULKS)).isEqualTo(new SharedDayRule.NotShared());
        }

        @Test
        void judge_with_no_target_offences_should_be_not_shared() {
            assertThat(SharedDayRule.judge(List.of(line(O1, TUESDAY, CLERK)), Set.of(), BULKS))
                    .isEqualTo(new SharedDayRule.NotShared());
        }
    }
}

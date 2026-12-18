package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;

@ExtendWith(MockitoExtension.class)
class TemplatePassTest {

    private static final UUID SOUND = UUID.fromString("b0000000-0000-4000-8000-000000000001");
    private static final UUID BROKEN = UUID.fromString("b0000000-0000-4000-8000-000000000002");
    private static final UUID UNREADABLE = UUID.fromString("b0000000-0000-4000-8000-000000000003");
    private static final UUID LOG_REF = UUID.fromString("c0000000-0000-4000-8000-000000000002");
    private static final UUID LINE_ID = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000001");
    private static final UUID UNKNOWN = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000009");

    @Mock
    private HearingRows rows;

    private static TemplateLine line(final UUID id, final UUID... children) {
        return new TemplateLine(id, List.of(children), null, null, null, null, null, null, null, null);
    }

    private static List<DueBatch> due(final UUID... batches) {
        return List.of(batches).stream().map(bulkId -> new DueBatch(bulkId, bulkId)).toList();
    }

    private void listed(final UUID... batches) {
        when(rows.duePendingBatches(eq(10), anySet())).thenReturn(due(batches));
    }

    @Nested
    @DisplayName("Judging a listed batch")
    class Judging {

        @Test
        void run_should_admit_a_batch_whose_links_hold_and_move_none_of_its_rows() {
            listed(SOUND);
            when(rows.storedTemplate(SOUND)).thenReturn(Optional.of(List.of(line(LINE_ID))));

            assertThat(new TemplatePass(rows).run(10)).containsExactly(SOUND);
            verify(rows, never()).failTemplateLink(any());
        }

        @Test
        void run_should_move_the_due_rows_of_a_batch_whose_links_are_broken_and_not_admit_it() {
            listed(SOUND, BROKEN);
            when(rows.storedTemplate(SOUND)).thenReturn(Optional.of(List.of()));
            when(rows.storedTemplate(BROKEN)).thenReturn(Optional.of(List.of(line(LINE_ID, UNKNOWN))));
            when(rows.failTemplateLink(BROKEN)).thenReturn(2);

            assertThat(new TemplatePass(rows).run(10)).containsExactly(SOUND);
            verify(rows).failTemplateLink(BROKEN);
        }

        @Test
        void run_with_no_due_batch_should_admit_none() {
            listed();

            assertThat(new TemplatePass(rows).run(10)).isEmpty();
        }
    }

    @Nested
    @DisplayName("Each batch judged once for the instance's life (plan.md, Template pass)")
    class JudgedOnce {

        @Test
        void run_should_judge_each_batch_once_and_move_a_broken_batchs_rows_each_time() {
            listed(SOUND, BROKEN);
            when(rows.storedTemplate(SOUND)).thenReturn(Optional.of(List.of()));
            when(rows.storedTemplate(BROKEN)).thenReturn(Optional.of(List.of(line(LINE_ID, LINE_ID))));
            when(rows.failTemplateLink(BROKEN)).thenReturn(1, 0);
            final TemplatePass pass = new TemplatePass(rows);

            assertThat(pass.run(10)).containsExactly(SOUND);
            assertThat(pass.run(10)).containsExactly(SOUND);
            verify(rows, times(1)).storedTemplate(SOUND);
            verify(rows, times(1)).storedTemplate(BROKEN);
            verify(rows, times(2)).failTemplateLink(BROKEN);
        }

        @Test
        void run_should_leave_out_of_the_list_the_batches_judged_intact_but_not_those_judged_broken() {
            when(rows.duePendingBatches(10, Set.of())).thenReturn(due(SOUND, BROKEN));
            when(rows.duePendingBatches(10, Set.of(SOUND))).thenReturn(List.of());
            when(rows.storedTemplate(SOUND)).thenReturn(Optional.of(List.of()));
            when(rows.storedTemplate(BROKEN)).thenReturn(Optional.of(List.of(line(LINE_ID, UNKNOWN))));
            final TemplatePass pass = new TemplatePass(rows);

            pass.run(10);
            pass.run(10);

            verify(rows).duePendingBatches(10, Set.of(SOUND));
        }

        @Test
        void run_should_admit_every_batch_judged_intact_even_one_not_listed_in_this_pass() {
            when(rows.duePendingBatches(eq(10), anySet())).thenReturn(due(SOUND)).thenReturn(List.of());
            when(rows.storedTemplate(SOUND)).thenReturn(Optional.of(List.of()));
            final TemplatePass pass = new TemplatePass(rows);

            assertThat(pass.run(10)).containsExactly(SOUND);
            assertThat(pass.run(10)).as("judged intact earlier, left out of the list").containsExactly(SOUND);
        }
    }

    @Nested
    @DisplayName("A stored template that cannot be read: a store fault kept to its batch")
    class Unreadable {

        @Test
        void run_should_neither_admit_nor_move_the_batch_log_its_reference_only_and_not_read_it_again() {
            when(rows.duePendingBatches(10, Set.of())).thenReturn(List.of(new DueBatch(UNREADABLE, LOG_REF),
                    new DueBatch(SOUND, SOUND)));
            when(rows.duePendingBatches(10, Set.of(UNREADABLE, SOUND))).thenReturn(List.of());
            when(rows.storedTemplate(UNREADABLE)).thenReturn(Optional.empty());
            when(rows.storedTemplate(SOUND)).thenReturn(Optional.of(List.of()));
            final TemplatePass pass = new TemplatePass(rows);

            final List<String> logs = CapturedLogs.during(() -> assertThat(pass.run(10)).containsExactly(SOUND));
            assertThat(pass.run(10)).containsExactly(SOUND);

            assertThat(logs).containsExactly("Stored template unreadable: batch=" + LOG_REF
                    + "; its PENDING rows are not claimed");
            verify(rows, times(1)).storedTemplate(UNREADABLE);
            verify(rows, never()).failTemplateLink(any());
        }
    }

    @Nested
    @DisplayName("The log of a move: the batch's log reference and the count only")
    class Logging {

        @Test
        void run_should_log_the_rows_moved_with_the_batchs_log_reference_only() {
            when(rows.duePendingBatches(eq(10), anySet())).thenReturn(List.of(new DueBatch(BROKEN, LOG_REF)));
            when(rows.storedTemplate(BROKEN)).thenReturn(Optional.of(List.of(line(LINE_ID, UNKNOWN))));
            when(rows.failTemplateLink(BROKEN)).thenReturn(2);

            assertThat(CapturedLogs.during(() -> new TemplatePass(rows).run(10))).containsExactly(
                    "Template links broken: batch=" + LOG_REF + ", rows moved to TECHNICAL_FAILURE (TEMPLATE_LINK)=2");
        }

        @Test
        void run_should_log_nothing_when_no_row_was_moved() {
            listed(BROKEN);
            when(rows.storedTemplate(BROKEN)).thenReturn(Optional.of(List.of(line(LINE_ID, UNKNOWN))));
            when(rows.failTemplateLink(BROKEN)).thenReturn(0);

            assertThat(CapturedLogs.during(() -> new TemplatePass(rows).run(10))).isEmpty();
        }
    }
}

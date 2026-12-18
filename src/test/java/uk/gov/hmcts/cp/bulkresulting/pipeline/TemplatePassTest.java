package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

@ExtendWith(MockitoExtension.class)
class TemplatePassTest {

    private static final UUID SOUND = UUID.fromString("b0000000-0000-4000-8000-000000000001");
    private static final UUID BROKEN = UUID.fromString("b0000000-0000-4000-8000-000000000002");
    private static final UUID LINE_ID = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000001");
    private static final UUID UNKNOWN = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-000000000009");

    @Mock
    private HearingRows rows;

    private static TemplateLine line(final UUID id, final UUID... children) {
        return new TemplateLine(id, List.of(children), null, null, null, null, null, null, null, null);
    }

    private void listed(final UUID... batches) {
        when(rows.duePendingBatches(10)).thenReturn(List.of(batches).stream()
                .map(bulkId -> new DueBatch(bulkId, bulkId)).toList());
    }

    @Test
    void run_should_admit_a_batch_whose_links_hold_and_move_none_of_its_rows() {
        listed(SOUND);
        when(rows.storedTemplate(SOUND)).thenReturn(List.of(line(LINE_ID)));

        assertThat(new TemplatePass(rows).run(10)).containsExactly(SOUND);
        verify(rows, never()).failTemplateLink(any());
    }

    @Test
    void run_should_move_the_due_rows_of_a_batch_whose_links_are_broken_and_not_admit_it() {
        listed(SOUND, BROKEN);
        when(rows.storedTemplate(SOUND)).thenReturn(List.of());
        when(rows.storedTemplate(BROKEN)).thenReturn(List.of(line(LINE_ID, UNKNOWN)));
        when(rows.failTemplateLink(BROKEN)).thenReturn(2);

        assertThat(new TemplatePass(rows).run(10)).containsExactly(SOUND);
        verify(rows).failTemplateLink(BROKEN);
    }

    @Test
    void run_should_judge_each_batch_once_for_the_instance_life_and_move_a_broken_batchs_rows_each_time() {
        listed(SOUND, BROKEN);
        when(rows.storedTemplate(SOUND)).thenReturn(List.of());
        when(rows.storedTemplate(BROKEN)).thenReturn(List.of(line(LINE_ID, LINE_ID)));
        when(rows.failTemplateLink(BROKEN)).thenReturn(1, 0);
        final TemplatePass pass = new TemplatePass(rows);

        assertThat(pass.run(10)).containsExactly(SOUND);
        assertThat(pass.run(10)).containsExactly(SOUND);
        verify(rows, times(1)).storedTemplate(SOUND);
        verify(rows, times(1)).storedTemplate(BROKEN);
        verify(rows, times(2)).failTemplateLink(BROKEN);
    }

    @Test
    void run_with_no_due_batch_should_admit_none() {
        listed();

        assertThat(new TemplatePass(rows).run(10)).isEmpty();
    }
}

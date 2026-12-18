package uk.gov.hmcts.cp.bulkresulting.scheduling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.annotation.Scheduled;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineWorker;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.TemplatePass;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DispatchGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;

@ExtendWith(MockitoExtension.class)
class PipelinePollerTest {

    @Mock
    private DispatchGate gate;
    @Mock
    private HearingRows rows;
    @Mock
    private TemplatePass templatePass;
    @Mock
    private PipelineWorker worker;

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void close() {
        executor.close();
    }

    @Test
    void a_closed_gate_should_claim_nothing() {
        new PipelinePoller(gate, rows, templatePass, worker, executor, 10).poll();

        verifyNoInteractions(rows, templatePass, worker);
    }

    @Test
    void an_open_gate_should_run_every_claimed_row_and_fail_the_poll_after_all_when_one_failed() {
        final PipelineRow first = PipelineFixtures.row(Step.DRAFT_SAVED, null, List.of(), null, 0, false);
        final PipelineRow second = PipelineFixtures.row(Step.DRAFT_SENT, null, List.of(), null, 0, false);
        when(gate.open()).thenReturn(true);
        when(rows.claim(anyString(), anyInt(), any())).thenReturn(List.of(first, second));
        doThrow(new IllegalStateException("boom")).when(worker).run(first);

        assertThatThrownBy(() -> new PipelinePoller(gate, rows, templatePass, worker, executor, 10).poll())
                .isInstanceOf(PipelinePoller.PipelineRunException.class);
        verify(worker).run(second);
    }

    @Test
    void an_open_gate_should_run_the_template_pass_first_and_claim_only_from_the_batches_it_admits() {
        final Set<UUID> admitted = Set.of(UUID.randomUUID());
        when(gate.open()).thenReturn(true);
        when(templatePass.run(10)).thenReturn(admitted);
        when(rows.claim(anyString(), eq(10), eq(admitted))).thenReturn(List.of());

        new PipelinePoller(gate, rows, templatePass, worker, executor, 10).poll();

        final InOrder order = inOrder(templatePass, rows);
        order.verify(templatePass).run(10);
        order.verify(rows).claim(anyString(), eq(10), eq(admitted));
        verifyNoInteractions(worker);
    }

    @Test
    void the_first_scheduled_poll_should_come_one_poll_interval_after_start_not_during_it() throws NoSuchMethodException {
        final Scheduled schedule = PipelinePoller.class.getMethod("poll").getAnnotation(Scheduled.class);

        assertThat(schedule.initialDelayString()).isEqualTo(schedule.fixedDelayString())
                .isEqualTo("${bulkresulting.pipeline.poll-interval}");
    }
}

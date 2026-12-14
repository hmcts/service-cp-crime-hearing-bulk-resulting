package uk.gov.hmcts.cp.bulkresulting.scheduling;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineWorker;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DispatchGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;

@ExtendWith(MockitoExtension.class)
class PipelinePollerTest {

    @Mock
    private DispatchGate gate;
    @Mock
    private HearingRows rows;
    @Mock
    private PipelineWorker worker;

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void close() {
        executor.close();
    }

    @Test
    void a_closed_gate_should_claim_nothing() {
        new PipelinePoller(gate, rows, worker, executor, 10).poll();

        verifyNoInteractions(rows, worker);
    }

    @Test
    void an_open_gate_should_run_every_claimed_row_and_fail_the_poll_after_all_when_one_failed() {
        final PipelineRow first = PipelineFixtures.row(Step.DRAFT_SAVED, null, List.of(), null, 0, false);
        final PipelineRow second = PipelineFixtures.row(Step.DRAFT_SENT, null, List.of(), null, 0, false);
        when(gate.open()).thenReturn(true);
        when(rows.claim(anyString(), anyInt())).thenReturn(List.of(first, second));
        doThrow(new IllegalStateException("boom")).when(worker).run(first);

        assertThatThrownBy(() -> new PipelinePoller(gate, rows, worker, executor, 10).poll())
                .isInstanceOf(PipelinePoller.PipelineRunException.class);
        verify(worker).run(second);
    }
}

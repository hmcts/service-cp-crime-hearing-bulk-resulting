package uk.gov.hmcts.cp.bulkresulting.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CallResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineWorker;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SendWindow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareBatch;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.Batches;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingCommands;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.InflightSlots;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ResultDefinitions;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;

/**
 * The worker's settings as {@link PipelineConfiguration} wires them from {@code bulkresulting.pipeline.*}
 * (004 plan.md, Pre-send check and Processing deadline): the pre-send check asks for connect + read
 * timeout plus the write reserve left before D; the send window is the setting's; the answer is
 * needed by the worker's monotonic deadline less the write reserve. Distinct values for every setting,
 * so a setting wired in another's place fails.
 */
@ExtendWith(MockitoExtension.class)
class PipelineConfigurationTest {

    private static final PipelineProperties SETTINGS = new PipelineProperties(Duration.ofSeconds(2), 10,
            Duration.ofMinutes(2), Duration.ofSeconds(90), Duration.ofSeconds(4), Duration.ofSeconds(6),
            Duration.ofSeconds(1), Duration.ofSeconds(60), List.of(Duration.ofSeconds(5)), Duration.ofMinutes(2),
            Duration.ofMinutes(15), Duration.ofSeconds(3), Duration.ofSeconds(14), "off");

    @Mock
    private HearingRows rows;
    @Mock
    private HearingCommands commands;
    @Mock
    private Batches batches;
    @Mock
    private ResultDefinitions definitions;
    @Mock
    private ReadStep readStep;
    @Mock
    private ExpiredWaitRule rule;
    @Mock
    private UnconfirmedMove move;
    @Mock
    private ObjectProvider<Clock> clock;
    @Mock
    private InflightSlots slots;

    @Test
    void the_worker_should_ask_for_connect_plus_read_timeout_plus_the_write_reserve_and_send_in_the_set_window() {
        when(clock.getIfAvailable(any())).thenReturn(Clock.systemUTC());
        final PipelineWorker worker = new PipelineConfiguration().pipelineWorker(rows, commands, batches, definitions, readStep,
                rule,
                move, SETTINGS, new NoOpPipelineObserver(), clock);
        final PipelineRow row = PipelineFixtures.row(Step.DRAFT_SAVED, null, List.of(), null, 0, false);
        when(rows.recordAttendanceSent(eq(row), anyString(), eq(PipelineFixtures.D1), eq(Duration.ofSeconds(60))))
                .thenReturn(Optional.of(4));
        when(rows.mayStillSend(row, 4, false, Duration.ofSeconds(23))).thenReturn(true);
        when(commands.attendance(any(), any())).thenReturn(new CallResult.Accepted());
        when(rows.release(row, 4)).thenReturn(true);

        worker.run(row);

        final ArgumentCaptor<SendWindow> window = ArgumentCaptor.forClass(SendWindow.class);
        verify(commands).attendance(any(), window.capture());
        assertThat(window.getValue().length()).as("the send window setting").isEqualTo(Duration.ofSeconds(4));
        assertThat(window.getValue().answerByNanos()).as("the monotonic deadline less the write reserve")
                .isEqualTo(row.deadlineNanos() - Duration.ofSeconds(6).toNanos());
    }

    @Test
    void the_worker_should_need_the_notepad_answers_by_the_deadline_less_the_write_reserve_and_the_idle_limit() {
        when(clock.getIfAvailable(any())).thenReturn(Clock.systemUTC());
        final PipelineWorker worker = new PipelineConfiguration().pipelineWorker(rows, commands, batches, definitions,
                readStep, rule, move, SETTINGS, new NoOpPipelineObserver(), clock);
        final PipelineRow row = PipelineFixtures.saveRow(null, 0, false);
        when(batches.shareBatch(PipelineFixtures.BULK)).thenReturn(new ShareBatch(List.of(), null));
        when(definitions.definitions(any(), any(), any(), any(), anyLong()))
                .thenReturn(new QueryResult.Rejected<>(400));

        worker.run(row);

        verify(definitions).definitions(any(), any(), any(), any(),
                eq(row.deadlineNanos() - Duration.ofSeconds(6).toNanos() - Duration.ofSeconds(1).toNanos()));
    }

    @Test
    void start_up_should_make_sure_of_the_slots_up_to_the_configured_cap() {
        new PipelineConfiguration().inflightSlotsAtStartUp(slots, new InflightProperties(15))
                .afterSingletonsInstantiated();

        verify(slots).ensure(15);
    }
}

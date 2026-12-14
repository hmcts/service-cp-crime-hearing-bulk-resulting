package uk.gov.hmcts.cp.bulkresulting.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.BULK;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D1;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.DAY;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.HEARING;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.attendanceId;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.cp.bulkresulting.events.port.IntakeLookup;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;

@ExtendWith(MockitoExtension.class)
class EventIntakeTest {

    private static final String ATTENDANCE = "public.hearing.defendant-attendance-updated";
    private static final PayloadFields GOOD = new PayloadFields(false, HEARING, D1, DAY, null, null, null, null);

    @Mock
    private IntakeLookup lookup;
    @Mock
    private KeptEventStore store;
    @Mock
    private OutcomeEventApplier applier;

    private EventIntake intake() {
        return new EventIntake(lookup, store, applier);
    }

    @Test
    void a_foreign_correlation_id_or_name_should_be_dropped_with_no_read() {
        final EventIntake intake = intake();

        assertThat(intake.accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, "ui-session-1", GOOD))).isFalse();
        assertThat(intake.accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, null, GOOD))).isFalse();
        assertThat(intake.accept(new ReceivedEvent(UUID.randomUUID(), "public.hearing.other", attendanceId(D1), GOOD)))
                .isFalse();
        verifyNoInteractions(lookup, store, applier);
    }

    @Test
    void a_bulk_id_naming_no_row_should_be_dropped_after_one_read() {
        when(lookup.keeps(BULK, HEARING, DAY)).thenReturn(false);

        assertThat(intake().accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1), GOOD))).isFalse();
        verifyNoInteractions(store, applier);
    }

    @Test
    void a_bulk_event_should_be_kept_then_applied() {
        final UUID eventId = UUID.randomUUID();
        when(lookup.keeps(BULK, HEARING, DAY)).thenReturn(true);
        when(store.keep(any(), isNull())).thenReturn(true);

        assertThat(intake().accept(new ReceivedEvent(eventId, ATTENDANCE, attendanceId(D1), GOOD))).isTrue();
        verify(applier).apply(new KeptEventKey(eventId, ATTENDANCE));
    }

    @Test
    void a_redelivery_or_a_malformed_event_should_not_be_applied() {
        when(lookup.keeps(BULK, HEARING, DAY)).thenReturn(true);
        when(store.keep(any(), isNull())).thenReturn(false);
        when(store.keep(any(), eq(OutcomeRules.MALFORMED_PAYLOAD))).thenReturn(true);

        intake().accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1), GOOD));
        intake().accept(new ReceivedEvent(UUID.randomUUID(), ATTENDANCE, attendanceId(D1),
                new PayloadFields(true, HEARING, D1, null, null, null, null, null)));

        verify(applier, never()).apply(any());
    }
}

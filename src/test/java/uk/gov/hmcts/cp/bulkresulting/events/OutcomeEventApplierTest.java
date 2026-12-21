package uk.gov.hmcts.cp.bulkresulting.events;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeTransactions.Result;

@ExtendWith(MockitoExtension.class)
class OutcomeEventApplierTest {

    private static final KeptEventKey KEY = new KeptEventKey(UUID.randomUUID(), "public.hearing.defendant-attendance-updated");

    @Mock
    private OutcomeTransactions transactions;
    @Mock
    private KeptEventStore store;
    @Mock
    private OutcomeEventObserver observer;

    @Test
    void a_settled_application_should_count_nothing() {
        when(transactions.applyOnce(eq(KEY), any())).thenReturn(Result.LOST).thenReturn(Result.DONE);

        new OutcomeEventApplier(transactions, store, observer).apply(KEY);

        verify(transactions, times(2)).applyOnce(eq(KEY), any());
        verify(store, never()).countFailure(any());
    }

    @Test
    void each_lost_compare_and_set_should_be_told_once() {
        when(transactions.applyOnce(eq(KEY), any())).thenReturn(Result.LOST).thenReturn(Result.LOST)
                .thenReturn(Result.DONE);

        new OutcomeEventApplier(transactions, store, observer).apply(KEY);

        verify(observer, times(2)).writeLost();
    }

    @Test
    void five_lost_judgements_should_be_counted_as_one_failure() {
        when(transactions.applyOnce(eq(KEY), any())).thenReturn(Result.LOST);

        new OutcomeEventApplier(transactions, store, observer).apply(KEY);

        verify(transactions, times(5)).applyOnce(eq(KEY), any());
        verify(store).countFailure(KEY);
    }

    @Test
    void a_failed_application_should_be_counted_and_a_failed_count_thrown() {
        when(transactions.applyOnce(eq(KEY), any())).thenThrow(new IllegalStateException("database"));
        when(store.countFailure(KEY)).thenReturn("RECEIVED").thenThrow(new IllegalStateException("database"));
        final OutcomeEventApplier applier = new OutcomeEventApplier(transactions, store, observer);

        applier.apply(KEY);
        assertThatThrownBy(() -> applier.apply(KEY)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void the_sweep_should_apply_each_due_event() {
        final OutcomeEventApplier applier = org.mockito.Mockito.mock(OutcomeEventApplier.class);
        when(store.due(100)).thenReturn(List.of(KEY));

        new EventSweep(store, applier, 100).sweep();

        verify(applier).apply(KEY);
    }
}

package uk.gov.hmcts.cp.bulkresulting.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeTransactions.Result;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingQueries;

@ExtendWith(MockitoExtension.class)
class OutcomeEventApplierTest {

    private static final KeptEventKey KEY = new KeptEventKey(UUID.randomUUID(), "public.hearing.defendant-attendance-updated");

    @Mock
    private OutcomeTransactions transactions;
    @Mock
    private KeptEventStore store;
    @Mock
    private OutcomeEventObserver observer;
    @Mock
    private HearingQueries queries;

    @Test
    void a_settled_application_should_count_nothing() {
        when(transactions.applyOnce(eq(KEY), any())).thenReturn(Result.LOST).thenReturn(Result.DONE);

        new OutcomeEventApplier(transactions, store, observer, queries).apply(KEY);

        verify(transactions, times(2)).applyOnce(eq(KEY), any());
        verify(store, never()).countFailure(any(), any());
    }

    @Test
    void each_lost_compare_and_set_should_be_told_once() {
        when(transactions.applyOnce(eq(KEY), any())).thenReturn(Result.LOST).thenReturn(Result.LOST)
                .thenReturn(Result.DONE);

        new OutcomeEventApplier(transactions, store, observer, queries).apply(KEY);

        verify(observer, times(2)).writeLost();
    }

    @Test
    void five_lost_judgements_should_be_counted_as_one_failure() {
        when(transactions.applyOnce(eq(KEY), any())).thenReturn(Result.LOST);

        new OutcomeEventApplier(transactions, store, observer, queries).apply(KEY);

        verify(transactions, times(5)).applyOnce(eq(KEY), any());
        verify(store).countFailure(KEY, Optional.empty());
    }

    @Test
    void a_failed_application_should_be_counted_and_a_failed_count_thrown() {
        when(transactions.applyOnce(eq(KEY), any())).thenThrow(new IllegalStateException("database"));
        when(store.countFailure(KEY, Optional.empty())).thenReturn("RECEIVED").thenThrow(new IllegalStateException("database"));
        final OutcomeEventApplier applier = new OutcomeEventApplier(transactions, store, observer, queries);

        applier.apply(KEY);
        assertThatThrownBy(() -> applier.apply(KEY)).isInstanceOf(IllegalStateException.class);
    }

    private static List<ILoggingEvent> countedLines(final Runnable work) {
        return applierLines(work).stream().filter(line -> line.getFormattedMessage().contains("counted as failed"))
                .toList();
    }

    private static List<ILoggingEvent> applierLines(final Runnable work) {
        final Logger logger = (Logger) LoggerFactory.getLogger(OutcomeEventApplier.class);
        final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            work.run();
        } finally {
            logger.detachAppender(appender);
        }
        return List.copyOf(appender.list);
    }

    @Test
    void a_failure_counted_below_the_limit_should_be_logged_at_warn() {
        when(transactions.applyOnce(eq(KEY), any())).thenThrow(new IllegalStateException("database"));
        when(store.countFailure(KEY, Optional.empty())).thenReturn("RECEIVED");
        final OutcomeEventApplier applier = new OutcomeEventApplier(transactions, store, observer, queries);

        assertThat(countedLines(() -> applier.apply(KEY))).singleElement()
                .extracting(ILoggingEvent::getLevel).isEqualTo(Level.WARN);
    }

    @Test
    void a_failure_counted_to_the_limit_should_be_logged_at_info_the_store_writing_the_one_warn_line() {
        when(transactions.applyOnce(eq(KEY), any())).thenThrow(new IllegalStateException("database"));
        when(store.countFailure(KEY, Optional.empty())).thenReturn("ERROR");
        final OutcomeEventApplier applier = new OutcomeEventApplier(transactions, store, observer, queries);

        assertThat(countedLines(() -> applier.apply(KEY))).singleElement()
                .extracting(ILoggingEvent::getLevel).isEqualTo(Level.INFO);
    }

    @Test
    void a_failure_another_application_holds_should_be_logged_at_info_as_not_counted() {
        when(transactions.applyOnce(eq(KEY), any())).thenThrow(new IllegalStateException("database"));
        when(store.countFailure(KEY, Optional.empty())).thenReturn(KeptEventStore.NOT_COUNTED);
        final OutcomeEventApplier applier = new OutcomeEventApplier(transactions, store, observer, queries);

        assertThat(countedLines(() -> applier.apply(KEY))).isEmpty();
    }

    @Test
    void a_failure_on_an_event_already_settled_should_be_logged_at_info_as_settled_not_as_counted() {
        when(transactions.applyOnce(eq(KEY), any())).thenThrow(new IllegalStateException("database"));
        when(store.countFailure(KEY, Optional.empty())).thenReturn(KeptEventStore.SETTLED);
        final OutcomeEventApplier applier = new OutcomeEventApplier(transactions, store, observer, queries);

        final List<ILoggingEvent> lines = applierLines(() -> applier.apply(KEY));

        assertThat(lines).noneMatch(line -> line.getFormattedMessage().contains("counted as failed"));
        assertThat(lines).filteredOn(line -> line.getFormattedMessage().contains("already settled")).singleElement()
                .satisfies(line -> assertThat(line.getLevel()).isEqualTo(Level.INFO))
                .satisfies(line -> assertThat(line.getFormattedMessage()).isEqualTo(
                        "Kept event failure not counted, the event is already settled: event=" + KEY.eventName()));
    }

    @Nested
    @DisplayName("STATE \"207\": claim, read with no transaction open, record under the claim (FR-018)")
    class SharedRead {

        private static final KeptEventKey MANAGE = new KeptEventKey(UUID.randomUUID(),
                "public.hearing.manage-results-failed");
        private static final UUID TOKEN = UUID.randomUUID();
        private static final UUID HEARING = UUID.randomUUID();
        private static final UUID SUBMITTER = UUID.randomUUID();
        private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
        private static final SharedReadClaim CLAIM = new SharedReadClaim(TOKEN, HEARING, DAY, SUBMITTER);
        private static final QueryResult<List<ShareLine>> ANSWER = new QueryResult.Ok<>(List.of());

        @Test
        void a_207_needing_the_read_should_claim_read_as_the_submitter_and_record_under_the_token() {
            when(transactions.applyOnce(eq(MANAGE), any())).thenReturn(Result.NEEDS_READ);
            when(transactions.claimForRead(MANAGE)).thenReturn(Optional.of(CLAIM));
            when(queries.shareResult(HEARING, DAY, SUBMITTER)).thenReturn(ANSWER);
            when(transactions.recordWithAnswer(eq(MANAGE), eq(TOKEN), any())).thenReturn(Result.DONE);

            new OutcomeEventApplier(transactions, store, observer, queries).apply(MANAGE);

            final InOrder order = inOrder(transactions, queries);
            order.verify(transactions).applyOnce(eq(MANAGE), any());
            order.verify(transactions).claimForRead(MANAGE);
            order.verify(queries).shareResult(HEARING, DAY, SUBMITTER);
            order.verify(transactions).recordWithAnswer(eq(MANAGE), eq(TOKEN), any());
            verify(store, never()).countFailure(any(), any());
        }

        @Test
        void the_recording_should_judge_with_the_answer_read() {
            final CorrelationId share = new CorrelationId(UUID.randomUUID(), HEARING, DAY, 1,
                    CorrelationId.CommandStep.SHARE, null);
            final KeptEvent event = new KeptEvent(UUID.randomUUID(), OutcomeEventName.MANAGE_RESULTS_FAILED, share,
                    new PayloadFields(false, HEARING, null, null, "STATE", "207", null, null));
            final HearingRowState row = new HearingRowState("IN_PROGRESS", null, null, 1, null, List.of(), null, null,
                    new ReadTargets(List.of()), 7, List.of(share.value()), 3, null, null, null, null);
            when(transactions.applyOnce(eq(MANAGE), any())).thenReturn(Result.NEEDS_READ);
            when(transactions.claimForRead(MANAGE)).thenReturn(Optional.of(CLAIM));
            when(queries.shareResult(HEARING, DAY, SUBMITTER)).thenReturn(ANSWER);
            final List<Decision> judged = new ArrayList<>();
            when(transactions.recordWithAnswer(eq(MANAGE), eq(TOKEN), any())).thenAnswer(call -> {
                final BiFunction<KeptEvent, HearingRowState, Decision> judge = call.getArgument(2);
                judged.add(judge.apply(event, row));
                return Result.DONE;
            });

            new OutcomeEventApplier(transactions, store, observer, queries).apply(MANAGE);

            assertThat(judged).as("an IN_PROGRESS row and a 200 with no line shared: the lagging read parks it")
                    .containsExactly(new Decision.Park(7, "ALL_TARGETS_SHARED_PENDING",
                            "step=share;attempt=1;event=manage-results-failed"));
        }

        @Test
        void a_lost_recording_should_be_judged_again_with_the_same_answer_and_no_second_read() {
            when(transactions.applyOnce(eq(MANAGE), any())).thenReturn(Result.NEEDS_READ);
            when(transactions.claimForRead(MANAGE)).thenReturn(Optional.of(CLAIM));
            when(queries.shareResult(HEARING, DAY, SUBMITTER)).thenReturn(ANSWER);
            when(transactions.recordWithAnswer(eq(MANAGE), eq(TOKEN), any())).thenReturn(Result.LOST)
                    .thenReturn(Result.DONE);

            new OutcomeEventApplier(transactions, store, observer, queries).apply(MANAGE);

            verify(queries, times(1)).shareResult(any(), any(), any());
            verify(transactions, times(1)).applyOnce(eq(MANAGE), any());
            verify(transactions, times(2)).recordWithAnswer(eq(MANAGE), eq(TOKEN), any());
            verify(observer, times(1)).writeLost();
            verify(store, never()).countFailure(any(), any());
        }

        @Test
        void five_lost_judgements_with_the_read_should_be_counted_as_one_failure_after_one_read() {
            when(transactions.applyOnce(eq(MANAGE), any())).thenReturn(Result.NEEDS_READ);
            when(transactions.claimForRead(MANAGE)).thenReturn(Optional.of(CLAIM));
            when(queries.shareResult(HEARING, DAY, SUBMITTER)).thenReturn(ANSWER);
            when(transactions.recordWithAnswer(eq(MANAGE), eq(TOKEN), any())).thenReturn(Result.LOST);

            new OutcomeEventApplier(transactions, store, observer, queries).apply(MANAGE);

            verify(queries, times(1)).shareResult(any(), any(), any());
            verify(transactions, times(5)).recordWithAnswer(eq(MANAGE), eq(TOKEN), any());
            verify(store).countFailure(MANAGE, Optional.of(TOKEN));
        }

        @Test
        void a_claim_refused_should_make_no_read_and_count_nothing() {
            when(transactions.applyOnce(eq(MANAGE), any())).thenReturn(Result.NEEDS_READ);
            when(transactions.claimForRead(MANAGE)).thenReturn(Optional.empty());

            new OutcomeEventApplier(transactions, store, observer, queries).apply(MANAGE);

            verify(transactions).claimForRead(MANAGE);
            verifyNoInteractions(queries);
            verify(transactions, never()).recordWithAnswer(any(), any(), any());
            verify(store, never()).countFailure(any(), any());
        }

        @Test
        void a_claim_refused_should_judge_the_event_again_and_count_nothing() {
            when(transactions.applyOnce(eq(MANAGE), any())).thenReturn(Result.NEEDS_READ).thenReturn(Result.DONE);
            when(transactions.claimForRead(MANAGE)).thenReturn(Optional.empty());

            new OutcomeEventApplier(transactions, store, observer, queries).apply(MANAGE);

            verify(transactions, times(2)).applyOnce(eq(MANAGE), any());
            verifyNoInteractions(queries);
            verify(store, never()).countFailure(any(), any());
        }

        @ParameterizedTest
        @EnumSource(value = Result.class, names = {"NEEDS_READ", "SKIPPED", "LOST"})
        void a_claim_refused_should_judge_once_more_only_and_leave_anything_but_a_change_settled(final Result again) {
            when(transactions.applyOnce(eq(MANAGE), any())).thenReturn(Result.NEEDS_READ).thenReturn(again);
            when(transactions.claimForRead(MANAGE)).thenReturn(Optional.empty());

            new OutcomeEventApplier(transactions, store, observer, queries).apply(MANAGE);

            verify(transactions, times(2)).applyOnce(eq(MANAGE), any());
            verify(transactions).claimForRead(MANAGE);
            verify(observer, never()).writeLost();
            verify(store, never()).countFailure(any(), any());
            verifyNoInteractions(queries);
        }

        @Test
        void an_interrupt_before_the_claim_should_take_no_claim_make_no_read_and_count_nothing() {
            when(transactions.applyOnce(eq(MANAGE), any())).thenAnswer(call -> {
                Thread.currentThread().interrupt();
                return Result.NEEDS_READ;
            });

            try {
                new OutcomeEventApplier(transactions, store, observer, queries).apply(MANAGE);
            } finally {
                assertThat(Thread.interrupted()).as("the interrupt is kept").isTrue();
            }

            verify(transactions, times(1)).applyOnce(eq(MANAGE), any());
            verify(transactions, never()).claimForRead(any());
            verifyNoInteractions(queries);
            verify(transactions, never()).recordWithAnswer(any(), any(), any());
            verify(store, never()).countFailure(any(), any());
        }

        @Test
        void a_read_ended_by_an_interrupt_should_not_be_recorded_and_its_claim_left_uncounted() {
            when(transactions.applyOnce(eq(MANAGE), any())).thenReturn(Result.NEEDS_READ);
            when(transactions.claimForRead(MANAGE)).thenReturn(Optional.of(CLAIM));
            when(queries.shareResult(HEARING, DAY, SUBMITTER)).thenAnswer(call -> {
                // As the HTTP client answers a read the workers' shutdownNow interrupted.
                Thread.currentThread().interrupt();
                return new QueryResult.Unavailable<>("failure=reset");
            });

            try {
                new OutcomeEventApplier(transactions, store, observer, queries).apply(MANAGE);
            } finally {
                assertThat(Thread.interrupted()).as("the interrupt is kept").isTrue();
            }

            verify(queries, times(1)).shareResult(HEARING, DAY, SUBMITTER);
            verify(transactions, never()).recordWithAnswer(any(), any(), any());
            verify(transactions, times(1)).applyOnce(eq(MANAGE), any());
            verify(store, never()).countFailure(any(), any());
            verify(observer, never()).writeLost();
        }

        @Test
        void a_read_that_throws_should_be_counted_as_a_failed_application() {
            when(transactions.applyOnce(eq(MANAGE), any())).thenReturn(Result.NEEDS_READ);
            when(transactions.claimForRead(MANAGE)).thenReturn(Optional.of(CLAIM));
            when(queries.shareResult(HEARING, DAY, SUBMITTER)).thenThrow(new IllegalStateException("synthetic"));

            new OutcomeEventApplier(transactions, store, observer, queries).apply(MANAGE);

            verify(store).countFailure(MANAGE, Optional.of(TOKEN));
            verify(transactions, never()).recordWithAnswer(any(), any(), any());
        }
    }

    @Test
    void the_sweep_should_apply_each_due_event() {
        final OutcomeEventApplier applier = org.mockito.Mockito.mock(OutcomeEventApplier.class);
        when(store.due(100)).thenReturn(List.of(KEY));

        new EventSweep(store, applier, 100).sweep();

        verify(applier).apply(KEY);
    }
}

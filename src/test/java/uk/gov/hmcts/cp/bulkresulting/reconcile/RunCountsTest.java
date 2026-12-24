package uk.gov.hmcts.cp.bulkresulting.reconcile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;

/**
 * A run's counts and the observation hook's no-op defaults (006 plan.md, Logging; FR-027), with the
 * fields 007's hook-calls.md names: the run's id, start and end, and a give-up's draft read.
 */
@DisplayName("Run counts and the observer's defaults")
class RunCountsTest {

    private static final UUID RUN = UUID.fromString("c0000000-0000-4000-8000-000000000001");
    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000601");
    private static final UUID HEARING = UUID.fromString("a0000000-0000-4000-8000-000000000601");
    private static final Instant START = Instant.parse("2026-12-01T10:00:00Z");
    private static final Instant END = Instant.parse("2026-12-01T10:03:45Z");

    private static RunCounts counts(final Map<String, Integer> settledByStatus) {
        return new RunCounts(settledByStatus, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
    }

    @Test
    void the_settled_counts_should_not_change_when_the_source_map_does() {
        final Map<String, Integer> source = new HashMap<>(Map.of("SUCCESS", 2));
        final RunCounts counts = counts(source);
        source.put("NOT_SHARED", 1);
        assertThat(counts.settledByStatus()).containsExactly(Map.entry("SUCCESS", 2));
    }

    @Test
    void no_settled_counts_should_be_refused() {
        assertThatThrownBy(() -> counts(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void a_null_settled_count_should_be_refused() {
        final Map<String, Integer> source = new HashMap<>();
        source.put("SUCCESS", null);
        assertThatThrownBy(() -> counts(source)).as("a null count refused, as Map.copyOf refused it")
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void the_settled_counts_should_iterate_in_status_order_and_refuse_changes() {
        final Map<String, Integer> source = new HashMap<>();
        List.of("TECHNICAL_FAILURE", "SUCCESS", "NOT_SHARED", "CONFLICT", "SHARED_ELSEWHERE", "NOT_ELIGIBLE",
                "DRAFT_IN_PROGRESS", "VALIDATION_FAILED").forEach(status -> source.put(status, status.length()));
        final RunCounts counts = counts(source);

        assertThat(counts.settledByStatus().keySet()).as("a stable key order").containsExactly("CONFLICT",
                "DRAFT_IN_PROGRESS", "NOT_ELIGIBLE", "NOT_SHARED", "SHARED_ELSEWHERE", "SUCCESS", "TECHNICAL_FAILURE",
                "VALIDATION_FAILED");
        assertThatThrownBy(() -> counts.settledByStatus().put("SUCCESS", 0))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void run_finished_should_carry_the_run_id_outcome_start_end_and_counts_alone() {
        final List<List<Class<?>>> runFinished = Arrays.stream(ReconcileObserver.class.getMethods())
                .filter(method -> "runFinished".equals(method.getName()))
                .map(Method::getParameterTypes).map(List::of).toList();

        assertThat(runFinished).as("runFinished as 007's hook-calls.md names it, and no other")
                .containsExactly(List.of(UUID.class, RunOutcome.class, Instant.class, Instant.class, RunCounts.class));
    }

    @Test
    @DisplayName("a give-up carries whether its draft read was made (a shape pin: T037 asserts the value the runner sets)")
    void a_give_up_should_carry_its_draft_read_as_a_shape_pin() {
        final GiveUpEvent made = new GiveUpEvent(new BulkRef(BULK, BULK), HEARING, Step.SHARE_SENT, 2, "NOT_SHARED",
                "OUTCOME_NOT_CONFIRMED", null, Boolean.TRUE, "synthetic-share", true);
        final GiveUpEvent notMade = new GiveUpEvent(new BulkRef(BULK, BULK), HEARING, Step.DRAFT_SENT, 1,
                "SHARED_ELSEWHERE", "UNATTRIBUTED", "ALL_TARGETS_SHARED_PENDING", null, null, false);

        assertThat(made.draftRead()).isTrue();
        assertThat(notMade.draftRead()).isFalse();
    }

    @Test
    void every_hook_of_the_no_op_observer_should_do_nothing_with_real_values() {
        final ReconcileObserver observer = new NoOpReconcileObserver();
        final BulkRef bulk = new BulkRef(BULK, BULK);
        assertThatCode(() -> {
            observer.hearingGivenUp(new GiveUpEvent(bulk, HEARING, Step.SHARE_SENT, 2, "NOT_SHARED",
                    "OUTCOME_NOT_CONFIRMED", null, Boolean.FALSE, "synthetic-share", true));
            observer.giveUpCorrected(new CorrectionEvent(bulk, HEARING, "NOT_SHARED", "SUCCESS", Step.SHARE_SENT, 2,
                    "synthetic-share"));
            observer.giveUpExpired(new ExpiryEvent(bulk, HEARING, Step.SHARE_SENT, 2, "synthetic-share",
                    "OUTCOME_NOT_CONFIRMED", null));
            observer.runFinished(RUN, RunOutcome.COMPLETED, START, END, counts(Map.of("SUCCESS", 1)));
        }).doesNotThrowAnyException();
    }
}

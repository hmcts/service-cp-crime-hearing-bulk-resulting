package uk.gov.hmcts.cp.bulkresulting.reconcile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** A run's counts and the observation hook's no-op defaults (006 plan.md, Logging; FR-027). */
@DisplayName("Run counts and the observer's defaults")
class RunCountsTest {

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
    void every_hook_should_do_nothing_by_default() {
        final ReconcileObserver observer = new ReconcileObserver() {
        };
        assertThatCode(() -> {
            observer.hearingGivenUp(null);
            observer.giveUpCorrected(null);
            observer.giveUpExpired(null);
            observer.runFinished(RunOutcome.COMPLETED, counts(Map.of()));
        }).doesNotThrowAnyException();
    }
}

package uk.gov.hmcts.cp.bulkresulting.submit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The reads one submit asks of each dependency, counted safely from parallel reads (003 plan, Logging). */
@DisplayName("Submit calls per dependency")
class SubmitCallsTest {

    private static final int READS = 500;

    @Test
    void counts_from_many_threads_at_once_should_all_be_kept() {
        final SubmitCalls calls = new SubmitCalls();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            IntStream.range(0, READS).forEach(read -> executor.submit(() -> {
                calls.count(SubmitCalls.HEARING);
                calls.count(read % 2 == 0 ? SubmitCalls.LISTING : SubmitCalls.REFERENCE_DATA);
            }));
        }

        assertThat(calls.counts()).isEqualTo(Map.of(SubmitCalls.HEARING, READS, SubmitCalls.LISTING, READS / 2,
                SubmitCalls.REFERENCE_DATA, READS / 2));
    }

    @Test
    void counts_should_be_in_name_order_and_a_copy_later_counts_do_not_change() {
        final SubmitCalls calls = new SubmitCalls();
        calls.count(SubmitCalls.USERSGROUPS);
        calls.count(SubmitCalls.HEARING);
        calls.count(SubmitCalls.REFERENCE_DATA);

        final Map<String, Integer> before = calls.counts();
        calls.count(SubmitCalls.HEARING);
        calls.count(SubmitCalls.LISTING);

        assertThat(before.keySet()).containsExactly(SubmitCalls.HEARING, SubmitCalls.REFERENCE_DATA,
                SubmitCalls.USERSGROUPS);
        assertThat(before).containsEntry(SubmitCalls.HEARING, 1).doesNotContainKey(SubmitCalls.LISTING);
        assertThat(calls.counts()).containsEntry(SubmitCalls.HEARING, 2).containsEntry(SubmitCalls.LISTING, 1);
    }
}

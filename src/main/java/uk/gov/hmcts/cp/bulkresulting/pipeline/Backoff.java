package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.Duration;
import java.util.List;

/**
 * Back-off between tries of one step (FR-035): 5, 10, 20, 40 s, then every 2 min, never past the
 * step's 15-minute budget (the store caps it at {@code step_started_at} + budget).
 *
 * @param steps  the first delays, by try
 * @param repeat the delay after them
 * @param budget the step's whole budget
 */
public record Backoff(List<Duration> steps, Duration repeat, Duration budget) {

    /**
     * Copies the list.
     *
     * @param steps  the delays
     * @param repeat the repeat
     * @param budget the budget
     */
    public Backoff {
        steps = List.copyOf(steps);
    }

    /**
     * The delay before the next try.
     *
     * @param attempts tries of the step so far, the one just failed included (from 1)
     * @return the delay
     */
    public Duration delay(final int attempts) {
        return attempts >= 1 && attempts <= steps.size() ? steps.get(attempts - 1) : repeat;
    }
}

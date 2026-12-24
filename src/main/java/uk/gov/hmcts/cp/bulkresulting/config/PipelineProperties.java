package uk.gov.hmcts.cp.bulkresulting.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * The pipeline's settings, {@code bulkresulting.pipeline.*} (004 data-model.md, Settings). Start-up
 * refuses an unsafe combination, naming the setting ({@link #check()}).
 *
 * @param pollInterval       between polls
 * @param workers            rows claimed per poll
 * @param claim              a claim's length
 * @param processingDeadline a run's deadline from its claim
 * @param sendWindow         the time a send needs before the deadline
 * @param writeReserve       the time a write may take
 * @param idleLimit          {@code idle_in_transaction_session_timeout}
 * @param eventWait          how long a sent command waits for its outcome
 * @param backoffSteps       the first back-off delays
 * @param backoffRepeat      the back-off after them
 * @param backoffBudget      a step's retry budget
 * @param connectTimeout     a command's connect timeout
 * @param readTimeout        a command's read timeout
 * @param dispatch           {@code off}, {@code on} or {@code unguarded}
 */
@Validated
@ConfigurationProperties("bulkresulting.pipeline")
public record PipelineProperties(@NotNull Duration pollInterval, @Min(1) int workers, @NotNull Duration claim,
                                 @NotNull Duration processingDeadline, @NotNull Duration sendWindow,
                                 @NotNull Duration writeReserve, @NotNull Duration idleLimit,
                                 @NotNull Duration eventWait, @NotEmpty List<Duration> backoffSteps,
                                 @NotNull Duration backoffRepeat, @NotNull Duration backoffBudget,
                                 @NotNull Duration connectTimeout, @NotNull Duration readTimeout,
                                 @NotBlank String dispatch) {

    private static final String PREFIX = "bulkresulting.pipeline.";
    /**
     * The whole queries (connect + read timeout each) a run's processing deadline must allow for: a read
     * makes at most two in turn ({@code get.hearing}, then the share result or the draft) and the save's
     * notepad reads take about one, so three leaves a query's margin.
     */
    private static final int HTTP_TRIES = 3;

    /** Copies the list. */
    public PipelineProperties {
        backoffSteps = backoffSteps == null ? List.of() : List.copyOf(backoffSteps);
    }

    /**
     * Refuses the combinations 004's data model names.
     *
     * @throws IllegalStateException naming the setting
     */
    public void check() {
        final Map<String, Duration> durations = new LinkedHashMap<>();
        durations.put("poll-interval", pollInterval);
        durations.put("claim", claim);
        durations.put("processing-deadline", processingDeadline);
        durations.put("send-window", sendWindow);
        durations.put("write-reserve", writeReserve);
        durations.put("idle-limit", idleLimit);
        durations.put("event-wait", eventWait);
        durations.put("backoff-repeat", backoffRepeat);
        durations.put("backoff-budget", backoffBudget);
        durations.put("connect-timeout", connectTimeout);
        durations.put("read-timeout", readTimeout);
        durations.forEach((setting, duration) -> require(duration.isPositive(), setting, "must be positive"));
        backoffSteps.forEach(step -> require(step.isPositive(), "backoff-steps", "must be positive"));
        require(processingDeadline.compareTo(claim) < 0, "processing-deadline", "must be less than the claim");
        require(processingDeadline.plus(writeReserve).plus(idleLimit).compareTo(claim) < 0, "claim",
                "must exceed processing-deadline + write-reserve + idle-limit");
        require(idleLimit.compareTo(writeReserve) < 0, "idle-limit", "must be less than write-reserve");
        // The save's notepad answers are needed by the deadline less the write reserve and the idle limit.
        require(connectTimeout.plus(readTimeout).multipliedBy(HTTP_TRIES).plus(writeReserve).plus(idleLimit)
                .compareTo(processingDeadline) < 0, "processing-deadline",
                "must exceed 3 x (connect-timeout + read-timeout) + write-reserve + idle-limit");
        require(sendWindow.compareTo(eventWait) < 0, "send-window", "must be less than event-wait");
        require(sendWindow.compareTo(connectTimeout.plus(readTimeout)) <= 0, "send-window",
                "must not exceed connect-timeout + read-timeout");
        require(connectTimeout.compareTo(sendWindow) <= 0, "connect-timeout", "must not exceed send-window");
    }

    private static void require(final boolean holds, final String setting, final String rule) {
        if (!holds) {
            throw new IllegalStateException(PREFIX + setting + " " + rule);
        }
    }
}

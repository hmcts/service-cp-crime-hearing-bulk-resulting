package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.Duration;

/**
 * A command's send window on the monotonic clock (FR-005a; plan.md, Write guard): started just
 * before the command's (b) is committed. The command client's write guard checks it when the HTTP
 * client first asks for the body, so a stalled worker never starts a send once it has passed. It also
 * carries the time by which the command's answer must arrive (plan.md, Processing deadline): the
 * worker's monotonic deadline less the write reserve, so the result can still be recorded.
 *
 * @param preparedNanos {@link System#nanoTime()} just before (b) was committed
 * @param length        the send window ({@code bulkresulting.pipeline.send-window})
 * @param answerByNanos {@link System#nanoTime()} by which the answer must arrive
 */
public record SendWindow(long preparedNanos, Duration length, long answerByNanos) {

    private static final Duration LEAST = Duration.ofMillis(1);

    /**
     * Whether the window has passed.
     *
     * @param nowNanos {@link System#nanoTime()} now
     * @return true once more than the window has gone by since (b)
     */
    public boolean passed(final long nowNanos) {
        return nowNanos - preparedNanos > length.toNanos();
    }

    /**
     * The request's timeout: {@code min(read timeout, time left)}, and at least 1 ms, as the HTTP
     * client needs a positive timeout. The pre-send check leaves a whole call's time before the
     * processing deadline, so the floor is reached only by a worker stalled past it.
     *
     * @param readTimeout the read timeout
     * @param nowNanos    {@link System#nanoTime()} now
     * @return the timeout
     */
    public Duration requestTimeout(final Duration readTimeout, final long nowNanos) {
        final Duration left = Duration.ofNanos(answerByNanos - nowNanos);
        final Duration timeout;
        if (left.compareTo(readTimeout) >= 0) {
            timeout = readTimeout;
        } else if (left.compareTo(LEAST) > 0) {
            timeout = left;
        } else {
            timeout = LEAST;
        }
        return timeout;
    }
}

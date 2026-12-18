package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.Duration;

/**
 * A command's send window on the monotonic clock (FR-005a; plan.md, Write guard): started just
 * before the command's (b) is committed. The command client's write guard checks it when the HTTP
 * client first asks for the body, so a stalled worker never starts a send once it has passed.
 *
 * @param preparedNanos {@link System#nanoTime()} just before (b) was committed
 * @param length        the send window ({@code bulkresulting.pipeline.send-window})
 */
public record SendWindow(long preparedNanos, Duration length) {

    /**
     * Whether the window has passed.
     *
     * @param nowNanos {@link System#nanoTime()} now
     * @return true once more than the window has gone by since (b)
     */
    public boolean passed(final long nowNanos) {
        return nowNanos - preparedNanos > length.toNanos();
    }
}

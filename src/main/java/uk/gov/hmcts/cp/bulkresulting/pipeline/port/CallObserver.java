package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

/**
 * The CP call hook (004 plan.md, Seams with 007): called by the pipeline's command and query clients
 * at the call boundary, once per attempt. 004's bean is {@code NoOpCallObserver}; 007 supplies its own.
 */
public interface CallObserver {

    /**
     * After each attempt of each CP call.
     *
     * @param attempt the attempt
     */
    default void attemptEnded(final CallAttempt attempt) {
        // No-op by default.
    }
}

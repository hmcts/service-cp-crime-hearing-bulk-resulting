package uk.gov.hmcts.cp.bulkresulting.events;

import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;

/**
 * The rejection rows of the outcome table (005 data-model, Outcome table; FR-012): what hearing's
 * manage-results-failed, share-results-failed and results-validation-failed make of the row waiting on
 * the command they answer, with the bounded failure detail written. Pure.
 */
public final class RejectionMapping {

    private RejectionMapping() {
    }

    /**
     * Maps a rejection.
     *
     * @param name      the event, one of the three rejections
     * @param id        the correlation id, naming the step and attempt
     * @param errorType hearing's {@code error.type} as stored, or null (absent, or not storable)
     * @param errorCode hearing's {@code error.code} as stored, or null (absent, or not storable)
     * @return the outcome
     */
    public static Outcome map(final OutcomeEventName name, final CorrelationId id, final String errorType,
                              final String errorCode) {
        return new Park(null, null);
    }

    /** What a rejection makes of the row. */
    public sealed interface Outcome permits Settle, Park, AllTargetsShared {
    }

    /**
     * A final status.
     *
     * @param status      the status
     * @param failureCode the failure code
     * @param detail      the bounded detail
     * @param errorType   hearing's type, only for a mapped pair, or null
     * @param errorCode   hearing's code, only for a mapped pair, or null
     */
    public record Settle(String status, String failureCode, String detail, String errorType, String errorCode)
            implements Outcome {
    }

    /**
     * A park: UNCONFIRMED with a park code.
     *
     * @param failureCode the park code
     * @param detail      the bounded detail
     */
    public record Park(String failureCode, String detail) implements Outcome {
    }

    /** A STATE "207" for a share: judged by the 207 rule (rule 8), not by this table. */
    public record AllTargetsShared() implements Outcome {
    }
}

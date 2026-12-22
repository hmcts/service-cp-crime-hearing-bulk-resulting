package uk.gov.hmcts.cp.bulkresulting.events;

import java.util.Map;
import java.util.Set;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId.CommandStep;

/**
 * The rejection rows of the outcome table (005 data-model, Outcome table; FR-012): what hearing's
 * manage-results-failed, share-results-failed and results-validation-failed make of the row waiting on
 * the command they answer, with the bounded failure detail written. Pure.
 */
public final class RejectionMapping {

    private static final String STATE = "STATE";
    private static final String VERSION = "VERSION";
    private static final String NOT_ELIGIBLE = "NOT_ELIGIBLE";
    private static final String CONFLICT_PENDING = "CONFLICT_PENDING";
    private static final String ALL_TARGETS_SHARED = "207";
    /** The STATE codes the outcome table maps, each to its NOT_ELIGIBLE failure code. */
    private static final Map<String, String> NOT_ELIGIBLE_STATES = Map.of("201", "SAVE_RESULTS_NOT_PERMITTED",
            "202", "SHARE_NOT_PERMITTED", "206", "HEARING_LOCKED");
    private static final Set<String> VERSION_CONFLICTS = Set.of("101", "102");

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
     * @throws IllegalArgumentException for an event that is not a rejection
     */
    public static Outcome map(final OutcomeEventName name, final CorrelationId id, final String errorType,
                              final String errorCode) {
        final String detail = detail(name, id);
        return switch (name) {
            case MANAGE_RESULTS_FAILED -> manageResultsFailed(id, errorType, errorCode, detail);
            case SHARE_RESULTS_FAILED -> new Settle(NOT_ELIGIBLE, "SHARE_RESULTS_FAILED", detail, null, null);
            case RESULTS_VALIDATION_FAILED -> new Settle("VALIDATION_FAILED", "RESULTS_VALIDATION_FAILED", detail, null,
                    null);
            case DRAFT_RESULT_SAVED, DEFENDANT_ATTENDANCE_UPDATED, HEARING_RESULTED_SUCCESS ->
                    throw new IllegalArgumentException("Not a rejection: " + name);
        };
    }

    /**
     * Whether hearing's error type and code are a pair the outcome table maps (FR-012): VERSION 101 or
     * 102, STATE 201, 202 or 206, or STATE 207 on a share; only such a pair is logged (FR-025).
     *
     * @param name      the event
     * @param id        the correlation id, naming the step
     * @param errorType hearing's {@code error.type}, or null
     * @param errorCode hearing's {@code error.code}, or null
     * @return true for a mapped pair of a manage-results-failed
     */
    public static boolean isMappedPair(final OutcomeEventName name, final CorrelationId id, final String errorType,
                                       final String errorCode) {
        return name == OutcomeEventName.MANAGE_RESULTS_FAILED && errorCode != null
                && (VERSION.equals(errorType) && VERSION_CONFLICTS.contains(errorCode)
                || STATE.equals(errorType) && NOT_ELIGIBLE_STATES.containsKey(errorCode)
                || STATE.equals(errorType) && ALL_TARGETS_SHARED.equals(errorCode) && id.step() == CommandStep.SHARE);
    }

    /**
     * The bounded failure detail every outcome of an answer starts with (data-model, {@code failure_detail}).
     *
     * @param name the event
     * @param id   the correlation id, naming the step and attempt
     * @return {@code step=..;attempt=..;event=..}, the event's short name
     */
    public static String detail(final OutcomeEventName name, final CorrelationId id) {
        return "step=" + id.step().token() + ";attempt=" + id.attempt() + ";event="
                + name.wireName().substring(name.wireName().lastIndexOf('.') + 1);
    }

    private static Outcome manageResultsFailed(final CorrelationId id, final String errorType, final String errorCode,
                                               final String detail) {
        final Outcome outcome;
        if (errorCode == null) {
            // Not storable, so no mapped pair: the immutable sets and map refuse a null lookup.
            outcome = unrecognised(errorType, null, detail);
        } else if (VERSION.equals(errorType) && VERSION_CONFLICTS.contains(errorCode)) {
            outcome = new Park(CONFLICT_PENDING, detail);
        } else if (STATE.equals(errorType) && NOT_ELIGIBLE_STATES.containsKey(errorCode)) {
            outcome = new Settle(NOT_ELIGIBLE, NOT_ELIGIBLE_STATES.get(errorCode), detail, errorType, errorCode);
        } else if (STATE.equals(errorType) && ALL_TARGETS_SHARED.equals(errorCode)
                && id.step() == CommandStep.SHARE) {
            outcome = new AllTargetsShared();
        } else {
            // Any other pair, a STATE "207" on a save included.
            outcome = unrecognised(errorType, errorCode, detail);
        }
        return outcome;
    }

    /** An unmapped pair: kept in the detail as stored, each part only when storable; never told as mapped. */
    private static Settle unrecognised(final String errorType, final String errorCode, final String detail) {
        return new Settle("TECHNICAL_FAILURE", "UNRECOGNISED_HEARING_ERROR", detail
                + (errorType == null ? "" : ";type=" + errorType) + (errorCode == null ? "" : ";code=" + errorCode),
                null, null);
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

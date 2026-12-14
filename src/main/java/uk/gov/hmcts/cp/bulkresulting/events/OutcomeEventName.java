package uk.gov.hmcts.cp.bulkresulting.events;

import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId.CommandStep;

/** The six hearing events the subscription selects, with the steps each answers (005 data-model). */
public enum OutcomeEventName {
    /** A save's answer. */
    DRAFT_RESULT_SAVED("public.hearing.draft-result-saved", EnumSet.of(CommandStep.SAVE)),
    /** An attendance's answer. */
    DEFENDANT_ATTENDANCE_UPDATED("public.hearing.defendant-attendance-updated", EnumSet.of(CommandStep.ATTENDANCE)),
    /** A share's success. */
    HEARING_RESULTED_SUCCESS("public.events.hearing.hearing-resulted-success", EnumSet.of(CommandStep.SHARE)),
    /** A save's or share's rejection. */
    MANAGE_RESULTS_FAILED("public.hearing.manage-results-failed", EnumSet.of(CommandStep.SAVE, CommandStep.SHARE)),
    /** A share's failure. */
    SHARE_RESULTS_FAILED("public.hearing.share-results-failed", EnumSet.of(CommandStep.SHARE)),
    /** A share's validation failure. */
    RESULTS_VALIDATION_FAILED("public.hearing.results-validation-failed", EnumSet.of(CommandStep.SHARE));

    private final String wire;
    private final Set<CommandStep> answered;

    OutcomeEventName(final String wireName, final Set<CommandStep> answers) {
        this.wire = wireName;
        this.answered = answers;
    }

    /**
     * The name on the wire ({@code CPPNAME}, {@code _metadata.name}).
     *
     * @return the name
     */
    public String wireName() {
        return wire;
    }

    /**
     * Whether this event answers a step (rule 3).
     *
     * @param step the step the correlation id names
     * @return true when it does
     */
    public boolean answers(final CommandStep step) {
        return answered.contains(step);
    }

    /**
     * The event for a wire name.
     *
     * @param wireName the name
     * @return the event, or empty for any other name
     */
    public static Optional<OutcomeEventName> fromWireName(final String wireName) {
        Optional<OutcomeEventName> found = Optional.empty();
        for (final OutcomeEventName name : values()) {
            if (name.wire.equals(wireName)) {
                found = Optional.of(name);
            }
        }
        return found;
    }
}

package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * Builds the draft's lines (FR-025; plan.md, Draft body). Not built yet.
 */
public final class DraftBuilder {

    private DraftBuilder() {
    }

    /**
     * The draft's lines, or why the template cannot be drafted.
     *
     * @param row         the hearing row
     * @param targets     the ids read, in hearing's order
     * @param template    the batch's stored template, in order
     * @param definitions the template's result definitions on the hearing date, by id
     * @param orderedDate the batch's hearing date
     * @return the lines, or the reason
     */
    public static Outcome lines(final HearingRowRef row, final ReadTargets targets, final List<TemplateLine> template,
                                final Map<UUID, ResultDefinition> definitions, final LocalDate orderedDate) {
        return new Built(List.of());
    }

    /** The builder's answer. */
    public sealed interface Outcome permits Built, Undraftable {
    }

    /**
     * The lines, offence by offence, each offence's in template order.
     *
     * @param lines the lines
     */
    public record Built(List<DraftLine> lines) implements Outcome {

        /**
         * Copies the list.
         *
         * @param lines the lines
         */
        public Built {
            lines = List.copyOf(lines);
        }
    }

    /**
     * A template line whose definition, a prompt whose definition prompt, or a child whose rule type is
     * missing on the date: the row becomes TECHNICAL_FAILURE (TEMPLATE_LINK) before the save is sent.
     *
     * @param detail the bounded cause, {@code failure=…}
     */
    public record Undraftable(String detail) implements Outcome {
    }
}

package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.util.Optional;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId.CommandStep;

/**
 * The one form of a command's reference (004 FR-043), used wherever a command is named in a log line, a
 * hook call or a record: the correlation id with the bulkId replaced by the {@code batchRef} where 003
 * withholds it, and an attendance's defendant by its position. Never the correlation id as sent.
 */
public final class CommandRef {

    private static final String SEPARATOR = ":";

    private CommandRef() {
    }

    /**
     * The reference of a command: the correlation id with the bulkId replaced by the {@code batchRef} where
     * it is withheld and an attendance's defendant by its position, from 1, among the defendants the row
     * read. Empty where it would be the correlation id as sent (a save or a share of a batch whose bulkId is
     * shown), or where the position is unknown.
     *
     * @param id       the correlation id
     * @param batchRef the batch's reference where its bulkId is withheld; null, or the bulkId itself, where it
     *                 is shown
     * @param targets  the ids the row read, or null before the read
     * @return the reference, or empty when there is none that may be written
     */
    public static Optional<String> from(final CorrelationId id, final UUID batchRef, final ReadTargets targets) {
        final boolean withheld = batchRef != null && !batchRef.equals(id.bulkId());
        final String base = String.join(SEPARATOR, (withheld ? batchRef : id.bulkId()).toString(),
                id.hearingId().toString(), id.hearingDay().toString(), Integer.toString(id.attempt()),
                id.step().token());
        Optional<String> ref = Optional.empty();
        if (id.step() == CommandStep.ATTENDANCE) {
            final int position = targets == null ? 0 : targets.distinctDefendantIds().indexOf(id.defendantId()) + 1;
            if (position > 0) {
                ref = Optional.of(base + SEPARATOR + position);
            }
        } else if (withheld) {
            ref = Optional.of(base);
        }
        return ref;
    }
}

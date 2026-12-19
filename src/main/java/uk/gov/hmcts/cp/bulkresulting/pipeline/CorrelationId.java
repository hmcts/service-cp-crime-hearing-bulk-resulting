package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.UUID;

/**
 * A command's {@code CPPCLIENTCORRELATIONID} (FR-017):
 * {@code bulkId:hearingId:hearingDay:attempt:step[:defendantId]}, with {@code step} {@code save},
 * {@code att} or {@code share} and the defendant on {@code att} only. A repeat of a step reuses it.
 *
 * @param bulkId      the batch
 * @param hearingId   the hearing
 * @param hearingDay  the hearing day
 * @param attempt     the attempt, from 1
 * @param step        the command
 * @param defendantId the defendant, on an attendance only
 */
public record CorrelationId(UUID bulkId, UUID hearingId, LocalDate hearingDay, int attempt, CommandStep step,
                            UUID defendantId) {

    private static final String SEPARATOR = ":";
    private static final int WITHOUT_DEFENDANT = 5;
    private static final int WITH_DEFENDANT = 6;

    /** The command a correlation id names. */
    public enum CommandStep {
        /** {@code save-draft-result-v2}. */
        SAVE("save"),
        /** {@code update-defendant-attendance-on-hearing-day}. */
        ATTENDANCE("att"),
        /** {@code share-days-results}. */
        SHARE("share");

        private final String wireToken;

        CommandStep(final String token) {
            this.wireToken = token;
        }

        /**
         * The token written in the id.
         *
         * @return the token
         */
        public String token() {
            return wireToken;
        }

        /* default */ static Optional<CommandStep> fromToken(final String token) {
            Optional<CommandStep> found = Optional.empty();
            for (final CommandStep step : values()) {
                if (step.wireToken.equals(token)) {
                    found = Optional.of(step);
                }
            }
            return found;
        }
    }

    /**
     * Checks the defendant is given exactly on an attendance.
     *
     * @param bulkId      the batch
     * @param hearingId   the hearing
     * @param hearingDay  the day
     * @param attempt     the attempt
     * @param step        the command
     * @param defendantId the defendant
     */
    public CorrelationId {
        if (attempt < 1 || step == CommandStep.ATTENDANCE == (defendantId == null)) {
            throw new IllegalArgumentException("A correlation id needs an attempt from 1 and a defendant on attendance only");
        }
    }

    /**
     * The attendance id for one defendant.
     *
     * @param row         the row
     * @param hearingDay  the hearing day
     * @param attempt     the attempt
     * @param defendantId the defendant
     * @return the id
     */
    public static CorrelationId attendance(final HearingRowRef row, final LocalDate hearingDay, final int attempt,
                                           final UUID defendantId) {
        return new CorrelationId(row.bulkId(), row.hearingId(), hearingDay, attempt, CommandStep.ATTENDANCE,
                defendantId);
    }

    /**
     * The save id of an attempt.
     *
     * @param row        the row
     * @param hearingDay the hearing day
     * @param attempt    the attempt
     * @return the id
     */
    public static CorrelationId save(final HearingRowRef row, final LocalDate hearingDay, final int attempt) {
        return new CorrelationId(row.bulkId(), row.hearingId(), hearingDay, attempt, CommandStep.SAVE, null);
    }

    /**
     * The share id of an attempt.
     *
     * @param row        the row
     * @param hearingDay the hearing day
     * @param attempt    the attempt
     * @return the id
     */
    public static CorrelationId share(final HearingRowRef row, final LocalDate hearingDay, final int attempt) {
        return new CorrelationId(row.bulkId(), row.hearingId(), hearingDay, attempt, CommandStep.SHARE, null);
    }

    /**
     * Parses an id from an event; anything else is empty, never an exception.
     *
     * @param value the header value
     * @return the id, or empty when it is not one of the service's ids
     */
    public static Optional<CorrelationId> parse(final String value) {
        Optional<CorrelationId> parsed = Optional.empty();
        if (value != null) {
            final String[] parts = value.split(SEPARATOR, -1);
            if (parts.length == WITHOUT_DEFENDANT || parts.length == WITH_DEFENDANT) {
                parsed = parseParts(parts);
            }
        }
        return parsed;
    }

    private static Optional<CorrelationId> parseParts(final String... parts) {
        Optional<CorrelationId> parsed;
        try {
            final Optional<CommandStep> step = CommandStep.fromToken(parts[4]);
            final UUID defendant = parts.length == WITH_DEFENDANT ? UUID.fromString(parts[5]) : null;
            parsed = step.map(command -> new CorrelationId(UUID.fromString(parts[0]), UUID.fromString(parts[1]),
                    LocalDate.parse(parts[2]), Integer.parseInt(parts[3]), command, defendant))
                    .filter(id -> id.value().equals(String.join(SEPARATOR, parts)));
        } catch (final IllegalArgumentException | DateTimeParseException notAnId) {
            parsed = Optional.empty();
        }
        return parsed;
    }

    /**
     * The header value.
     *
     * @return the id as sent
     */
    public String value() {
        final String base = String.join(SEPARATOR, bulkId.toString(), hearingId.toString(), hearingDay.toString(),
                Integer.toString(attempt), step.token());
        return defendantId == null ? base : base + SEPARATOR + defendantId;
    }

    @Override
    public String toString() {
        return value();
    }
}

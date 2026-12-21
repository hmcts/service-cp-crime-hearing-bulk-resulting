package uk.gov.hmcts.cp.bulkresulting.events.persistence;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.MDC;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeEventName;
import uk.gov.hmcts.cp.bulkresulting.events.RejectionMapping;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId.CommandStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;

/**
 * One line about a kept event (FR-010, FR-025): its fields are put in the MDC for that line only, spelt
 * as 007's telemetry contract names them, and hold identifiers and codes only. Never the correlation id
 * as received, a user or defendant id, a name, free text or a body: the bulkId is replaced by the
 * {@code batchRef} where 003 withholds it, an attendance's defendant by its position, and hearing's
 * error type and code are written only for a pair the outcome table maps.
 */
final class OutcomeLogLine {

    /** The WARN message of an event left in ERROR, one text for every store that writes it (FR-010). */
    /* default */ static final String IN_ERROR = "Kept event in ERROR: event={}, reason={}";
    private static final String SEPARATOR = ":";

    private final Map<String, String> fields = new LinkedHashMap<>();
    private boolean atWarn;
    private String format;
    private Object[] arguments;

    private OutcomeLogLine(final UUID eventId, final String eventName) {
        put("eventName", eventName);
        put("eventId", eventId);
    }

    /**
     * A line about one event.
     *
     * @param eventId   the event id
     * @param eventName the event's name
     * @return the line
     */
    /* default */ static OutcomeLogLine about(final UUID eventId, final String eventName) {
        return new OutcomeLogLine(eventId, eventName);
    }

    /**
     * The batch, hearing, step, attempt and command reference the correlation id names.
     *
     * @param id   the correlation id
     * @param row  the facts read with the row
     * @return this line
     */
    /* default */ OutcomeLogLine command(final CorrelationId id, final RowFacts row) {
        if (row.batchRef() == null) {
            put("bulkId", id.bulkId());
        } else {
            put("batchRef", row.batchRef());
        }
        put("hearingId", id.hearingId());
        put("step", id.step().token());
        put("attempt", id.attempt());
        commandRef(id, row).ifPresent(ref -> put("commandRef", ref));
        return this;
    }

    /**
     * 004's command reference (004 FR-043): the correlation id with the bulkId replaced by the
     * {@code batchRef} where it is withheld and an attendance's defendant by its position, from 1, among
     * the defendants the row read. Null where it would be the correlation id as received (a save or a
     * share of a batch whose bulkId is shown), which FR-025 forbids, or where the position is unknown.
     */
    private static Optional<String> commandRef(final CorrelationId id, final RowFacts row) {
        final String base = String.join(SEPARATOR, (row.batchRef() == null ? id.bulkId() : row.batchRef()).toString(),
                id.hearingId().toString(), id.hearingDay().toString(), Integer.toString(id.attempt()),
                id.step().token());
        Optional<String> ref = Optional.empty();
        if (id.step() == CommandStep.ATTENDANCE) {
            final int position = row.targets() == null ? 0
                    : row.targets().distinctDefendantIds().indexOf(id.defendantId()) + 1;
            if (position > 0) {
                ref = Optional.of(base + SEPARATOR + position);
            }
        } else if (row.batchRef() != null) {
            ref = Optional.of(base);
        }
        return ref;
    }

    /**
     * The row's status before and after.
     *
     * @param from the status read
     * @param to   the status written, the same when the row is unchanged
     * @return this line
     */
    /* default */ OutcomeLogLine statuses(final String from, final String to) {
        put("fromStatus", from);
        put("toStatus", to);
        return this;
    }

    /**
     * The failure code written.
     *
     * @param failureCode the code, or null
     * @return this line
     */
    /* default */ OutcomeLogLine failureCode(final String failureCode) {
        put("failureCode", failureCode);
        return this;
    }

    /**
     * Hearing's error type and code, written only for a pair the outcome table maps.
     *
     * @param name      the event
     * @param id        the correlation id
     * @param errorType hearing's type, or null
     * @param errorCode hearing's code, or null
     * @return this line
     */
    /* default */ OutcomeLogLine hearingError(final OutcomeEventName name, final CorrelationId id, final String errorType,
                                final String errorCode) {
        if (RejectionMapping.isMappedPair(name, id, errorType, errorCode)) {
            put("hearingErrorType", errorType);
            put("hearingErrorCode", errorCode);
        }
        return this;
    }

    /**
     * The message, at INFO.
     *
     * @param message   the message, interpolating only bounded values
     * @param arguments its arguments
     * @return this line
     */
    /* default */ OutcomeLogLine info(final String message, final Object... arguments) {
        return message(false, message, arguments);
    }

    /**
     * The message, at WARN.
     *
     * @param message   the message, interpolating only bounded values
     * @param arguments its arguments
     * @return this line
     */
    /* default */ OutcomeLogLine warn(final String message, final Object... arguments) {
        return message(true, message, arguments);
    }

    private OutcomeLogLine message(final boolean warnLevel, final String message, final Object... args) {
        this.atWarn = warnLevel;
        this.format = message;
        this.arguments = Arrays.copyOf(args, args.length);
        return this;
    }

    /**
     * Writes the line with its fields in the MDC, then puts back what the MDC held before.
     *
     * @param logger the logger
     */
    /* default */ void writeTo(final Logger logger) {
        final Map<String, String> before = new LinkedHashMap<>();
        fields.keySet().forEach(key -> before.put(key, MDC.get(key)));
        try {
            fields.forEach(MDC::put);
            if (atWarn) {
                logger.warn(format, arguments);
            } else {
                logger.info(format, arguments);
            }
        } finally {
            before.forEach(OutcomeLogLine::restore);
        }
    }

    private static void restore(final String key, final String value) {
        if (value == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, value);
        }
    }

    private void put(final String key, final Object value) {
        if (value != null) {
            fields.put(key, value.toString());
        }
    }

    /**
     * What the line needs of the hearing row and its batch.
     *
     * @param batchRef the batch's reference where its bulkId is withheld, or null
     * @param status   the row's status, or null when not read
     * @param targets  the ids the row read, or null before the read
     */
    /* default */ record RowFacts(UUID batchRef, String status, ReadTargets targets) {

        /** No row read. */
        /* default */ static final RowFacts NONE = new RowFacts(null, null, null);
    }
}

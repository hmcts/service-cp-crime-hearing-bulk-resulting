package uk.gov.hmcts.cp.bulkresulting.events.jms;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.MissingNode;
import uk.gov.hmcts.cp.bulkresulting.events.PayloadFields;
import uk.gov.hmcts.cp.bulkresulting.events.ReceivedEvent;

/**
 * Reads a message's text into a {@link ReceivedEvent} (005 contracts/hearing-public-events.md,
 * Envelope): {@code _metadata.id}, {@code _metadata.name}, {@code _metadata.correlation.client}, and
 * only the payload fields 005 reads. Text that is not a JSON object, or has no valid id or name, is
 * unreadable.
 */
@SuppressWarnings("PMD.NullAssignment")
public final class EnvelopeReader {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Pattern RULE_ID = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final int MAX_RULES = 50;
    private static final String METADATA = "_metadata";

    private EnvelopeReader() {
    }

    /**
     * Reads one message.
     *
     * @param text the message text
     * @return the event
     * @throws UnreadableEnvelopeException when it is not an event
     */
    public static ReceivedEvent read(final String text) {
        final JsonNode root = parse(text);
        final JsonNode metadata = root.path(METADATA);
        final UUID eventId = uuidOrNull(metadata.path("id"));
        final JsonNode name = metadata.path("name");
        if (eventId == null || !name.isString() || name.asString().isEmpty()) {
            throw new UnreadableEnvelopeException("The message has no valid _metadata.id or _metadata.name");
        }
        final JsonNode correlation = metadata.path("correlation").path("client");
        return new ReceivedEvent(eventId, name.asString(), correlation.isString() ? correlation.asString() : null,
                payload(root, name.asString()), instantOrNull(metadata.path("createdAt")));
    }

    /** {@code _metadata.createdAt}, for the lag only: absent or unreadable is null, never a failure. */
    private static Instant instantOrNull(final JsonNode node) {
        Instant instant = null;
        if (node.isString()) {
            try {
                instant = OffsetDateTime.parse(node.asString()).toInstant();
            } catch (final DateTimeParseException unreadable) {
                instant = null;
            }
        }
        return instant;
    }

    private static JsonNode parse(final String text) {
        final JsonNode root;
        try {
            root = text == null ? null : MAPPER.readTree(text);
        } catch (final JacksonException unreadable) {
            throw new UnreadableEnvelopeException("The message is not JSON");
        }
        if (root == null || !root.isObject()) {
            throw new UnreadableEnvelopeException("The message is not a JSON object");
        }
        return root;
    }

    private static PayloadFields payload(final JsonNode root, final String name) {
        final Fields fields = new Fields();
        final UUID hearingId = fields.uuid(root.path("hearingId"));
        final UUID defendantId = fields.uuid(root.path("defendantId"));
        final JsonNode info = root.path("info").isObject() ? root.path("info") : root.path("metaData");
        final JsonNode day = switch (name) {
            case "public.hearing.defendant-attendance-updated" -> root.path("attendanceDay").path("day");
            case "public.hearing.manage-results-failed" -> info.path("hearingDay");
            case "public.hearing.results-validation-failed" -> root.path("hearingDay");
            default -> MissingNode.getInstance();
        };
        final LocalDate hearingDay = fields.date(day);
        final JsonNode error = root.path("error");
        final String errorType = fields.text(error.path("type"));
        final String errorCode = fields.text(error.path("code"));
        final Integer lastUpdatedVersion = fields.integer(info.path("lastUpdatedVersion"));
        return new PayloadFields(fields.malformed, hearingId, defendantId, hearingDay, errorType, errorCode,
                lastUpdatedVersion, rules(root.path("rulesEvaluated")));
    }

    /** Support information only: kept when bounded, otherwise null, never an error. */
    private static List<String> rules(final JsonNode node) {
        List<String> rules = null;
        if (node.isArray() && node.size() <= MAX_RULES) {
            final List<String> read = new ArrayList<>();
            node.forEach(rule -> {
                if (rule.isString() && RULE_ID.matcher(rule.asString()).matches()) {
                    read.add(rule.asString());
                }
            });
            rules = read.size() == node.size() ? read : null;
        }
        return rules;
    }

    private static UUID uuidOrNull(final JsonNode node) {
        UUID id = null;
        if (node.isString()) {
            try {
                id = UUID.fromString(node.asString());
            } catch (final IllegalArgumentException notUuid) {
                id = null;
            }
        }
        return id;
    }

    /** Reads optional fields, noting any present but malformed. */
    private static final class Fields {

        private boolean malformed;

        private static boolean absent(final JsonNode node) {
            return node.isMissingNode() || node.isNull();
        }

        /* default */ UUID uuid(final JsonNode node) {
            UUID value = null;
            if (!absent(node)) {
                value = uuidOrNull(node);
                malformed |= value == null;
            }
            return value;
        }

        /* default */ LocalDate date(final JsonNode node) {
            LocalDate value = null;
            if (!absent(node)) {
                try {
                    value = node.isString() ? LocalDate.parse(node.asString()) : null;
                } catch (final DateTimeParseException notDate) {
                    value = null;
                }
                malformed |= value == null;
            }
            return value;
        }

        /* default */ String text(final JsonNode node) {
            String value = null;
            if (!absent(node)) {
                value = node.isString() && !node.asString().isEmpty() ? node.asString() : null;
                malformed |= value == null;
            }
            return value;
        }

        /* default */ Integer integer(final JsonNode node) {
            Integer value = null;
            if (!absent(node)) {
                value = node.isInt() ? node.asInt() : null;
                malformed |= value == null;
            }
            return value;
        }
    }
}

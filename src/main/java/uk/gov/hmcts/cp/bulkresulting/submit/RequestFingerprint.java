package uk.gov.hmcts.cp.bulkresulting.submit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * What recognises a resend of the same submission (FR-003): the SHA-256, in lowercase hex, of a
 * canonical JSON of the submission without its {@code bulkId}. Keys are sorted and there is no
 * whitespace; an absent value, a null and an empty list are alike (left out); UUIDs are lowercase and
 * dates ISO; the attendance is taken after its default; hearing ids are sorted; template lines, their
 * prompts and child line ids keep the order sent. Prompt values and labels are hashed exactly as sent.
 */
public final class RequestFingerprint {

    private static final int CONTROL_LIMIT = 0x20;

    private RequestFingerprint() {
    }

    /**
     * Fingerprints a submission.
     *
     * @param submission the submission, attendance default applied
     * @return 64 lowercase hex characters
     */
    public static String compute(final Submission submission) {
        final Map<String, Object> canonical = new TreeMap<>();
        canonical.put("attendanceType", submission.attendanceType().name());
        canonical.put("courtCentreId", submission.courtCentreId());
        canonical.put("hearingDate", submission.hearingDate().toString());
        canonical.put("hearingIds", submission.hearingIds().stream().map(RequestFingerprint::uuid).sorted().toList());
        canonical.put("template", submission.template().stream().map(RequestFingerprint::line).toList());
        final StringBuilder json = new StringBuilder(512);
        write(json, canonical);
        return sha256(json.toString());
    }

    private static Map<String, Object> line(final TemplateLine line) {
        final Map<String, Object> fields = new TreeMap<>();
        fields.put("autoPopulateBooleanResult", line.autoPopulateBooleanResult());
        fields.put("category", line.category());
        fields.put("childLineIds", line.childLineIds());
        fields.put("level", line.level() == null ? null : line.level().name());
        fields.put("lineId", line.lineId());
        fields.put("nonStandaloneAncillaryResult", line.nonStandaloneAncillaryResult());
        fields.put("prompts", line.prompts().stream().map(RequestFingerprint::prompt).toList());
        fields.put("resultDefinitionId", line.resultDefinitionId());
        fields.put("resultLabel", line.resultLabel());
        fields.put("shortCode", line.shortCode());
        return fields;
    }

    private static Map<String, Object> prompt(final TemplatePrompt prompt) {
        final Map<String, Object> fields = new TreeMap<>();
        fields.put("id", prompt.id());
        fields.put("label", prompt.label());
        fields.put("promptRef", prompt.promptRef());
        fields.put("value", prompt.value());
        fields.put("welshValue", prompt.welshValue());
        return fields;
    }

    private static String uuid(final UUID id) {
        return id.toString().toLowerCase(Locale.ROOT);
    }

    @SuppressWarnings("unchecked")
    private static void write(final StringBuilder json, final Object value) {
        if (value instanceof Map<?, ?> map) {
            writeObject(json, (Map<String, Object>) map);
        } else if (value instanceof List<?> list) {
            json.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    json.append(',');
                }
                write(json, list.get(i));
            }
            json.append(']');
        } else if (value instanceof Boolean flag) {
            json.append(flag);
        } else if (value instanceof UUID id) {
            writeString(json, uuid(id));
        } else {
            writeString(json, String.valueOf(value));
        }
    }

    private static void writeObject(final StringBuilder json, final Map<String, Object> map) {
        json.append('{');
        boolean first = true;
        for (final Map.Entry<String, Object> entry : map.entrySet()) {
            if (!isAbsent(entry.getValue())) {
                if (!first) {
                    json.append(',');
                }
                first = false;
                writeString(json, entry.getKey());
                json.append(':');
                write(json, entry.getValue());
            }
        }
        json.append('}');
    }

    private static boolean isAbsent(final Object value) {
        return value == null || value instanceof List<?> list && list.isEmpty();
    }

    private static void writeString(final StringBuilder json, final String text) {
        json.append('"');
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                json.append('\\').append(c);
            } else if (c < CONTROL_LIMIT) {
                json.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            } else {
                json.append(c);
            }
        }
        json.append('"');
    }

    private static String sha256(final String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 is not available", missing);
        }
    }
}

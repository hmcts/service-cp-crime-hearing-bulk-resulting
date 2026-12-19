package uk.gov.hmcts.cp.bulkresulting.batch;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CourtClerk;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareBatch;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.Batches;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;

/**
 * The share's read of its batch over {@code bulk_resulting}: the stored template, in 003's stored form
 * and order, and the clerk profile ({@code court_clerk}). A field the stored form leaves out is read as
 * absent; a batch with no clerk, or a stored value of the wrong type, is a store fault, never guessed.
 * Reads one row by its key and takes no lock; neither value ever changes once 003 has written it.
 */
public class JdbcBatches implements Batches {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final JdbcClient jdbcClient;

    /**
     * Creates the reader.
     *
     * @param jdbcClient the JDBC client
     */
    public JdbcBatches(final JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    public ShareBatch shareBatch(final UUID bulkId) {
        final Stored stored = jdbcClient.sql("""
                        SELECT template::text AS template, court_clerk::text AS clerk
                        FROM bulk_resulting WHERE bulk_id = :bulkId""")
                .param("bulkId", bulkId)
                .query((rs, rowNum) -> new Stored(rs.getString("template"), rs.getString("clerk")))
                .single();
        return new ShareBatch(template(MAPPER.readTree(present(stored.template(), "template"))),
                clerk(MAPPER.readTree(present(stored.clerk(), "clerk profile"))));
    }

    /** The batch's two stored columns, as text. */
    private record Stored(String template, String clerk) {
    }

    private static String present(final String column, final String what) {
        if (column == null) {
            throw new IllegalStateException("A batch at the share has no " + what);
        }
        return column;
    }

    private static JsonNode array(final JsonNode node, final String what) {
        if (!node.isArray()) {
            throw new IllegalStateException("A stored " + what + " is not an array");
        }
        return node;
    }

    @SuppressWarnings("PMD.AvoidInstantiatingObjectsInLoops") // one line, with its links and prompts, per stored line
    private static List<TemplateLine> template(final JsonNode stored) {
        final List<TemplateLine> lines = new ArrayList<>();
        for (final JsonNode line : array(stored, "template")) {
            final List<UUID> children = new ArrayList<>();
            optionalArray(line.path("childLineIds"), "child link list")
                    .forEach(child -> children.add(required(child)));
            final List<TemplatePrompt> prompts = new ArrayList<>();
            optionalArray(line.path("prompts"), "prompt list").forEach(prompt -> prompts.add(new TemplatePrompt(
                    uuid(prompt.path("id")),
                    text(prompt.path("promptRef")), text(prompt.path("label")), text(prompt.path("value")),
                    text(prompt.path("welshValue")))));
            final String level = text(line.path("level"));
            final JsonNode ancillary = line.path("nonStandaloneAncillaryResult");
            lines.add(new TemplateLine(uuid(line.path("lineId")), children, uuid(line.path("resultDefinitionId")),
                    text(line.path("shortCode")), text(line.path("resultLabel")),
                    level == null ? null : resultLevel(level), text(line.path("category")),
                    absent(ancillary) ? null : bool(ancillary), uuid(line.path("autoPopulateBooleanResult")),
                    prompts));
        }
        return lines;
    }

    private static JsonNode optionalArray(final JsonNode node, final String what) {
        return absent(node) ? node : array(node, what);
    }

    private static CourtClerk clerk(final JsonNode clerk) {
        if (!clerk.isObject()) {
            throw new IllegalStateException("A batch at the share has no clerk profile");
        }
        return new CourtClerk(required(clerk.path("userId")), text(clerk.path("firstName")),
                text(clerk.path("lastName")));
    }

    private static boolean absent(final JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }

    private static UUID uuid(final JsonNode node) {
        return absent(node) ? null : required(node);
    }

    private static UUID required(final JsonNode node) {
        if (!node.isString()) {
            throw new IllegalStateException("A stored id is not a string");
        }
        try {
            return UUID.fromString(node.asString());
        } catch (final IllegalArgumentException notAUuid) {
            throw new IllegalStateException("A stored id is not a UUID", notAUuid);
        }
    }

    private static ResultLevel resultLevel(final String level) {
        try {
            return ResultLevel.valueOf(level);
        } catch (final IllegalArgumentException unknown) {
            throw new IllegalStateException("A stored level names no result level", unknown);
        }
    }

    private static String text(final JsonNode node) {
        if (!absent(node) && !node.isString()) {
            throw new IllegalStateException("A stored text field is not a string");
        }
        return absent(node) ? null : node.asString();
    }

    private static Boolean bool(final JsonNode node) {
        if (!node.isBoolean()) {
            throw new IllegalStateException("A stored flag is not a boolean");
        }
        return node.asBoolean();
    }
}

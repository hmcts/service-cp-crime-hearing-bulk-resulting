package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.Court;
import uk.gov.hmcts.cp.bulkresulting.search.port.Courts;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.port.CourtCentres;
import uk.gov.hmcts.cp.bulkresulting.template.ResultDefinitionFacts;
import uk.gov.hmcts.cp.bulkresulting.template.port.ResultDefinitions;

/**
 * Reference data, as the calling user: an OU code's court centre id and courtroom names, from
 * {@code GET /courtrooms?oucode=} (the search); and, for the submit (003 contracts/consumed-apis.md),
 * a court centre's OU code from {@code GET /organisation-units/{id}} (read 2), where a 404 or an
 * object without {@code oucode} is absent and any other answer, a 2xx with no body, a blank body or a
 * JSON {@code null} included, is a bad response (502); and
 * the template's result definitions valid on the hearing date from
 * {@code GET /result-definitions?on=&ids=} (read 6), where an id missing from the answer has no
 * definition on the date and an answer failing read 6's response checks is a bad response (502).
 */
public class ReferenceDataClient implements Courts, CourtCentres, ResultDefinitions {

    /** Short name used in logs and errors. */
    public static final String DEPENDENCY = Courts.DEPENDENCY;
    private static final String PATH = "/referencedata-query-api/query/api/rest/referencedata/courtrooms";
    private static final String ACCEPT = "application/vnd.referencedata.ou-courtrooms+json";
    private static final String UNIT_PATH =
            "/referencedata-query-api/query/api/rest/referencedata/organisation-units/{courtCentreId}";
    private static final String UNIT_ACCEPT = "application/vnd.referencedata.query.organisation-unit+json";
    private static final String DEFINITIONS_PATH =
            "/referencedata-query-api/query/api/rest/referencedata/result-definitions";
    private static final String DEFINITIONS_ACCEPT =
            "application/vnd.referencedata.query-result-definitions-by-ids+json";
    private static final Map<String, ResultLevel> LEVELS =
            Map.of("C", ResultLevel.CASE, "D", ResultLevel.DEFENDANT, "O", ResultLevel.OFFENCE);
    private static final int HTTP_OK = 200;

    private final CpHttpClient http;

    /**
     * Creates the client.
     *
     * @param http the Common Platform HTTP client
     */
    public ReferenceDataClient(final CpHttpClient http) {
        this.http = http;
    }

    /**
     * The court centre with an OU code.
     *
     * @param ouCode the OU code
     * @param caller the calling user
     * @return the court, or empty when reference data lists no organisation unit with the OU code; an
     *     answer with no list, or whose unit has no valid id, is a bad response (502)
     */
    @Override
    public Optional<Court> court(final String ouCode, final CallerContext caller) {
        final Map<String, Object> query = new HashMap<>();
        query.put("oucode", ouCode);
        final JsonNode units = http.getJson(DEPENDENCY, http.uri(PATH, query), ACCEPT, caller)
                .map(body -> body.get("organisationunits"))
                .filter(JsonNode::isArray)
                .orElseThrow(() -> malformed("reference data answered without an organisation units array"));
        return toCourt(ouCode, units.valueStream().toList());
    }

    /**
     * The OU code of a court centre (003 consumed read 2).
     *
     * @param courtCentreId the court centre
     * @param caller        the submitter
     * @return the OU code, or empty for a 404 or a unit with no OU code
     */
    @Override
    public Optional<String> ouCode(final UUID courtCentreId, final CallerContext caller) {
        return http.getJsonOrNotFound(DEPENDENCY, http.uri(UNIT_PATH, Map.of(), courtCentreId), UNIT_ACCEPT, caller)
                .flatMap(ReferenceDataClient::toOuCode);
    }

    /**
     * The result definitions valid on a date, by id (003 consumed read 6).
     *
     * @param on     the hearing date
     * @param ids    the template's result definition ids
     * @param caller the submitter
     * @return the definitions by id, of the ids asked for only (an entry for any other id is left out)
     */
    @Override
    public Map<UUID, ResultDefinitionFacts> validOn(final LocalDate on, final Set<UUID> ids, final CallerContext caller) {
        final Map<UUID, ResultDefinitionFacts> definitions = new HashMap<>();
        if (!ids.isEmpty()) {
            final Map<String, Object> query = new LinkedHashMap<>();
            query.put("on", on.toString());
            query.put("ids", String.join(",", new TreeSet<>(ids).stream().map(UUID::toString).toList()));
            final JsonNode body = http.getJson(DEPENDENCY, http.uri(DEFINITIONS_PATH, query), DEFINITIONS_ACCEPT, caller)
                    .orElseThrow(() -> malformed("reference data answered with no result definitions"));
            final JsonNode entries = body.get("resultDefinitions");
            if (!body.isObject() || entries == null || !entries.isArray()) {
                throw malformed("reference data answered without a result definitions array");
            }
            for (final JsonNode entry : entries) {
                final ResultDefinitionFacts facts = toFacts(entry);
                if (ids.contains(facts.id())) {
                    definitions.put(facts.id(), facts);
                }
            }
        }
        return Map.copyOf(definitions);
    }

    /** One entry, checked field by field (consumed read 6); any failed check is a bad response (502). */
    private static ResultDefinitionFacts toFacts(final JsonNode entry) {
        if (!entry.isObject()) {
            throw malformed("reference data answered with a result definition that is not an object");
        }
        final UUID id = JsonFields.uuid(entry, "id")
                .orElseThrow(() -> malformed("reference data answered with a result definition without a valid id"));
        final String shortCode = string(entry, "shortCode", true)
                .filter(code -> !code.isBlank())
                .orElseThrow(() -> malformed("reference data answered with a result definition without a short code"));
        final ResultLevel level = Optional.ofNullable(LEVELS.get(string(entry, "level", true).orElseThrow()))
                .orElseThrow(() -> malformed("reference data answered with a result definition of no known level"));
        final List<String> groups = string(entry, "resultDefinitionGroup", false).stream()
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::trim)
                .filter(group -> !group.isEmpty())
                .toList();
        return new ResultDefinitionFacts(id, shortCode, string(entry, "label", true).orElseThrow(), level,
                string(entry, "category", true).orElseThrow(), string(entry, "financial", false).orElse(null), groups,
                excludedFromResults(entry));
    }

    /**
     * A string field: a required one must be a string; an optional one absent or null is empty, and
     * otherwise must be a string.
     */
    private static Optional<String> string(final JsonNode entry, final String field, final boolean required) {
        final JsonNode value = entry.get(field);
        final Optional<String> result;
        if (value != null && value.isString()) {
            result = Optional.of(value.asString());
        } else if (!required && (value == null || value.isNull())) {
            result = Optional.empty();
        } else {
            throw malformed("reference data answered with a result definition field that is not a string");
        }
        return result;
    }

    private static boolean excludedFromResults(final JsonNode entry) {
        final JsonNode value = entry.get("excludedFromResults");
        if (value != null && !value.isNull() && !value.isBoolean()) {
            throw malformed("reference data answered with an exclusion flag that is not a boolean");
        }
        return value != null && value.asBoolean(false);
    }

    /** An object whose {@code oucode}, absent or null meaning none, is otherwise a non-blank string (502). */
    private static Optional<String> toOuCode(final JsonNode unit) {
        if (!unit.isObject()) {
            throw malformed("reference data answered with an organisation unit that is not an object");
        }
        final JsonNode ouCode = unit.get("oucode");
        final Optional<String> result;
        if (ouCode == null || ouCode.isNull()) {
            result = Optional.empty();
        } else if (ouCode.isString() && !ouCode.asString().isBlank()) {
            result = Optional.of(ouCode.asString());
        } else {
            throw malformed("reference data answered with an OU code that is not a non-blank string");
        }
        return result;
    }

    private static CpDependencyException malformed(final String message) {
        return new CpDependencyException(DEPENDENCY, CpDependencyException.Kind.BAD_RESPONSE, HTTP_OK, message);
    }

    private static Optional<Court> toCourt(final String ouCode, final List<JsonNode> units) {
        return units.stream()
                .filter(unit -> JsonFields.text(unit, "oucode").map(ouCode::equalsIgnoreCase).orElse(false))
                .findFirst()
                .map(unit -> new Court(JsonFields.uuid(unit, "id").orElseThrow(() -> malformed(
                        "reference data answered with an organisation unit without a valid id")), ouCode,
                        roomNames(unit)));
    }

    // A missing courtroom name is held as an empty one and a blank one as it is, so the courtroom is
    // still at the court; Court.courtRoomName reports both as no name, so it sorts last and its
    // group has no name.
    private static Map<UUID, String> roomNames(final JsonNode unit) {
        final Map<UUID, String> names = new LinkedHashMap<>();
        for (final JsonNode room : JsonFields.array(unit, "courtrooms")) {
            JsonFields.uuid(room, "id").ifPresent(id ->
                    names.put(id, JsonFields.text(room, "courtroomName").orElse("")));
        }
        return names;
    }
}

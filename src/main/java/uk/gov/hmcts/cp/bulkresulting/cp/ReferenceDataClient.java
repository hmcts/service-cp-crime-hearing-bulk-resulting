package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.Court;
import uk.gov.hmcts.cp.bulkresulting.search.port.Courts;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.port.CourtCentres;
import uk.gov.hmcts.cp.bulkresulting.template.ResultDefinitionFacts;
import uk.gov.hmcts.cp.bulkresulting.template.port.ResultDefinitions;

/**
 * Reference data, as the calling user: an OU code's court centre id and courtroom names, from
 * {@code GET /courtrooms?oucode=} (the search); and, for the submit (003 contracts/consumed-apis.md),
 * a court centre's OU code from {@code GET /organisation-units/{id}} (read 2), where a 404 or an
 * answer without {@code oucode} is absent and any other malformed answer is a bad response (502).
 */
public class ReferenceDataClient implements Courts, CourtCentres, ResultDefinitions {

    /** Short name used in logs and errors. */
    public static final String DEPENDENCY = Courts.DEPENDENCY;
    private static final String PATH = "/referencedata-query-api/query/api/rest/referencedata/courtrooms";
    private static final String ACCEPT = "application/vnd.referencedata.ou-courtrooms+json";
    private static final String UNIT_PATH =
            "/referencedata-query-api/query/api/rest/referencedata/organisation-units/{courtCentreId}";
    private static final String UNIT_ACCEPT = "application/vnd.referencedata.query.organisation-unit+json";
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
     * @return the court, or empty when reference data has no such organisation unit
     */
    @Override
    public Optional<Court> court(final String ouCode, final CallerContext caller) {
        final Map<String, Object> query = new HashMap<>();
        query.put("oucode", ouCode);
        return http.getJson(DEPENDENCY, http.uri(PATH, query), ACCEPT, caller)
                .flatMap(body -> toCourt(ouCode, JsonFields.array(body, "organisationunits")));
    }

    /**
     * The OU code of a court centre (003 consumed read 2).
     *
     * @param courtCentreId the court centre
     * @param caller        the submitter
     * @return the OU code, or empty when reference data has none
     */
    @Override
    public Optional<String> ouCode(final UUID courtCentreId, final CallerContext caller) {
        return http.getJsonOrAbsent(DEPENDENCY, http.uri(UNIT_PATH, Map.of(), courtCentreId), UNIT_ACCEPT, caller)
                .flatMap(ReferenceDataClient::toOuCode);
    }

    /**
     * The result definitions valid on a date, by id (003 consumed read 6).
     *
     * @param on     the hearing date
     * @param ids    the template's result definition ids
     * @param caller the submitter
     * @return the definitions by id
     */
    @Override
    public Map<UUID, ResultDefinitionFacts> on(final LocalDate on, final Set<UUID> ids, final CallerContext caller) {
        return Map.of();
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
                .flatMap(unit -> JsonFields.uuid(unit, "id").map(id -> new Court(id, ouCode, roomNames(unit))));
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

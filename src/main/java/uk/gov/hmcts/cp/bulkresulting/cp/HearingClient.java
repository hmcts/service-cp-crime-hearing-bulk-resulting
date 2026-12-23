package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.HearingFacts;
import uk.gov.hmcts.cp.bulkresulting.submit.port.Hearings;

/**
 * Reads one hearing from hearing's {@code hearing.get.hearing}, as the submitter (003 consumed API 3).
 * A 404, or a 200 object without {@code hearing}, means hearing does not return it to the submitter; a
 * 200 whose body is not an object, or is empty, blank or a JSON {@code null}, is unreadable (502
 * {@code DEPENDENCY_FAILED}), never "no hearing" (400 {@code HEARING_NOT_FOUND}).
 *
 * <p>Read: {@code hearing.courtCentre.id} and each {@code hearing.hearingDays[].sittingDay}'s date
 * (its first ten characters) for the court checks; {@code hearing.prosecutionCases[].id} (in
 * hearing's order) and each case's {@code defendants[].id} and {@code masterDefendantId}, the last
 * two only for the telemetry decision. The court centre id must be a UUID, the hearing days an
 * array whose sitting days are strings of at least ten characters starting with an ISO date, and
 * every case and defendant must carry a valid id, or the answer is unreadable (502).</p>
 */
public class HearingClient implements Hearings {

    /** Short name used in logs and errors. */
    public static final String DEPENDENCY = "hearing";
    private static final String PATH = "/hearing-query-api/query/api/rest/hearing/hearings/{hearingId}";
    private static final String ACCEPT = "application/vnd.hearing.get.hearing+json";
    private static final String ID = "id";
    private static final String MASTER_DEFENDANT_ID = "masterDefendantId";
    private static final int DATE_LENGTH = 10;

    private final CpHttpClient http;

    /**
     * Creates the client.
     *
     * @param http the Common Platform HTTP client
     */
    public HearingClient(final CpHttpClient http) {
        this.http = http;
    }

    @Override
    public Optional<HearingFacts> hearing(final UUID hearingId, final CallerContext caller) {
        return http.getJsonOrNotFound(DEPENDENCY, http.uri(PATH, Map.of(), hearingId), ACCEPT, caller)
                .map(HearingClient::hearingOf)
                .filter(hearing -> !hearing.isNull())
                .map(hearing -> facts(hearingId, hearing));
    }

    /** The answer's {@code hearing}; an answer that is not an object is unreadable (502), never "no hearing". */
    private static JsonNode hearingOf(final JsonNode body) {
        if (!body.isObject()) {
            throw malformed("hearing answered with a body that is not an object");
        }
        return body.get("hearing");
    }

    private static HearingFacts facts(final UUID hearingId, final JsonNode hearing) {
        if (!hearing.isObject()) {
            throw malformed("hearing answered with a hearing that is not an object");
        }
        final List<UUID> caseIds = new ArrayList<>();
        final Set<UUID> personIds = new HashSet<>();
        for (final JsonNode prosecutionCase : arrayWhenPresent(hearing, "prosecutionCases")) {
            caseIds.add(required(prosecutionCase, ID));
            for (final JsonNode defendant : arrayWhenPresent(prosecutionCase, "defendants")) {
                personIds.add(required(defendant, ID));
                if (defendant.hasNonNull(MASTER_DEFENDANT_ID)) {
                    personIds.add(required(defendant, MASTER_DEFENDANT_ID));
                }
            }
        }
        return new HearingFacts(hearingId, courtCentreId(hearing), sittingDates(hearing), caseIds, personIds);
    }

    /** {@code courtCentre.id}, required and a UUID (consumed read 3), otherwise 502. */
    private static UUID courtCentreId(final JsonNode hearing) {
        final JsonNode courtCentre = hearing.get("courtCentre");
        if (courtCentre == null || !courtCentre.isObject()) {
            throw malformed("hearing answered with no court centre");
        }
        return required(courtCentre, ID);
    }

    /**
     * Each {@code hearingDays[].sittingDay}'s date, its first ten characters, in hearing's order;
     * {@code hearingDays} must be an array and each sitting day a string of at least ten characters
     * starting with an ISO date, otherwise 502.
     */
    private static List<LocalDate> sittingDates(final JsonNode hearing) {
        final JsonNode hearingDays = hearing.get("hearingDays");
        if (hearingDays == null || !hearingDays.isArray()) {
            throw malformed("hearing answered with hearing days that are not an array");
        }
        final List<LocalDate> dates = new ArrayList<>();
        for (final JsonNode day : hearingDays) {
            final JsonNode sittingDay = day.get("sittingDay");
            if (sittingDay == null || !sittingDay.isString() || sittingDay.asString().length() < DATE_LENGTH) {
                throw malformed("hearing answered with a hearing day without a sitting day");
            }
            dates.add(isoDate(sittingDay.asString().substring(0, DATE_LENGTH)));
        }
        return dates;
    }

    private static LocalDate isoDate(final String value) {
        try {
            return LocalDate.parse(value);
        } catch (final DateTimeParseException notDate) {
            throw malformed("hearing answered with a sitting day that does not start with an ISO date");
        }
    }

    /** A field absent or null is empty; present, it must be an array (consumed read 3), otherwise 502. */
    private static List<JsonNode> arrayWhenPresent(final JsonNode node, final String field) {
        final JsonNode value = node.get(field);
        if (value != null && !value.isNull() && !value.isArray()) {
            throw malformed("hearing answered with a list field that is not an array");
        }
        return JsonFields.array(node, field);
    }

    private static CpDependencyException malformed(final String message) {
        return new CpDependencyException(DEPENDENCY, CpDependencyException.Kind.BAD_RESPONSE, 200, message);
    }

    private static UUID required(final JsonNode node, final String field) {
        return JsonFields.uuid(node, field).orElseThrow(() -> malformed("hearing answered with an entry without a valid id"));
    }
}

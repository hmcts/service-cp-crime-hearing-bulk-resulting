package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.search.port.HearingDrafts;

/**
 * Reads a hearing's draft result for a day from hearing's {@code hearing.get-draft-result-v2},
 * fresh on every call, and classifies the answer without reading the draft's content.
 *
 * <ul>
 *     <li>a top-level {@code version} that is a whole number: a draft with that version;</li>
 *     <li>no {@code version}, a string {@code body} and an object {@code __metadata__}: the
 *     compressed form, a draft that is not bulk's;</li>
 *     <li>no {@code version} and a {@code targets} array (possibly empty): no draft;</li>
 *     <li>anything else, an empty body included: a bad response (502).</li>
 * </ul>
 */
public class HearingDraftClient implements HearingDrafts {

    /** Short name used in logs and errors. */
    public static final String DEPENDENCY = "hearing";
    private static final String PATH =
            "/hearing-query-api/query/api/rest/hearing/hearings/{hearingId}/{hearingDay}/draft-result";
    private static final String ACCEPT = "application/vnd.hearing.get-draft-result-v2+json";
    private static final String VERSION = "version";
    private static final int HTTP_OK = 200;

    private final CpHttpClient http;

    /**
     * Creates the client.
     *
     * @param http the Common Platform HTTP client
     */
    public HearingDraftClient(final CpHttpClient http) {
        this.http = http;
    }

    /**
     * The hearing's draft for the day.
     *
     * @param hearingId the hearing
     * @param day       the hearing day searched, sent as {@code yyyy-MM-dd}
     * @param caller    the calling user
     * @return the draft, or no draft
     * @throws CpDependencyException when no usable answer arrives
     */
    @Override
    public HearingDraft draft(final UUID hearingId, final LocalDate day, final CallerContext caller) {
        final JsonNode body = http.getJson(DEPENDENCY, http.uri(PATH, Map.of(), hearingId, day.toString()),
                ACCEPT, caller).orElseThrow(() -> unusable("an empty body"));
        return classify(body);
    }

    private static HearingDraft classify(final JsonNode body) {
        if (!body.isObject()) {
            throw unusable("a body that is not an object");
        }
        final HearingDraft draft;
        if (body.has(VERSION)) {
            draft = versioned(body.get(VERSION));
        } else if (body.path("body").isString() && body.path("__metadata__").isObject()) {
            draft = new HearingDraft.NotBulks();
        } else if (body.path("targets").isArray()) {
            draft = new HearingDraft.None();
        } else {
            throw unusable("a body of no known shape");
        }
        return draft;
    }

    private static HearingDraft versioned(final JsonNode version) {
        if (!version.isIntegralNumber() || !version.canConvertToInt()) {
            throw unusable("a version that is not a whole number");
        }
        return new HearingDraft.Versioned(version.intValue());
    }

    private static CpDependencyException unusable(final String what) {
        return new CpDependencyException(DEPENDENCY, CpDependencyException.Kind.BAD_RESPONSE, HTTP_OK,
                "hearing answered the draft read with " + what);
    }
}

package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.cp.hearing.DraftAnswerParser;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.search.port.HearingDrafts;

/**
 * Reads a hearing's draft result for a day from hearing's {@code hearing.get-draft-result-v2},
 * fresh on every call, and classifies the answer with {@link DraftAnswerParser}, shared with the
 * pipeline's read step. An empty body is a bad response (502), as is a body of no known shape.
 */
public class HearingDraftClient implements HearingDrafts {

    /** Short name used in logs and errors. */
    public static final String DEPENDENCY = "hearing";
    private static final String PATH =
            "/hearing-query-api/query/api/rest/hearing/hearings/{hearingId}/{hearingDay}/draft-result";
    private static final String ACCEPT = "application/vnd.hearing.get-draft-result-v2+json";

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
                ACCEPT, caller).orElseThrow(() -> DraftAnswerParser.unusable("an empty body"));
        return DraftAnswerParser.classify(body);
    }
}

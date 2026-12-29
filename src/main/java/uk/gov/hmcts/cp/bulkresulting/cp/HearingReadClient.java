package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.cp.hearing.DraftAnswerParser;
import uk.gov.hmcts.cp.bulkresulting.pipeline.HearingRead;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingQueries;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;

/**
 * Hearing's queries for the pipeline's read step, as the submitter (004 contracts/consumed-apis.md,
 * Hearing queries): {@code get.hearing}, {@code get-draft-result-v2} and {@code get-share-result-v2}.
 * Each call is made through {@link PipelineQueryHttp}: as the submitter, with no correlation id, one
 * request with the pipeline's timeouts and no retry (the worker backs off, FR-035), the result
 * classified by FR-034's query column only. A draft answer is classified by {@link DraftAnswerParser},
 * the parser the search uses.
 */
public class HearingReadClient implements HearingQueries {

    /** Short name used in logs. */
    public static final String DEPENDENCY = "hearing";
    private static final String QUERY = "/hearing-query-api/query/api/rest/hearing/hearings/{hearingId}";
    private static final String HEARING_TYPE = "application/vnd.hearing.get.hearing+json";
    private static final String DRAFT_TYPE = "application/vnd.hearing.get-draft-result-v2+json";
    private static final String SHARE_TYPE = "application/vnd.hearing.get-share-result-v2+json";
    private static final String ID = "id";
    private static final int DATE_LENGTH = 10;
    private static final String STEP = "read";

    private final PipelineQueryHttp http;

    /**
     * Creates the client.
     *
     * @param baseUrl        {@code CP_BASE_URL}
     * @param connectTimeout the connect timeout
     * @param readTimeout    the read timeout
     */
    public HearingReadClient(final String baseUrl, final Duration connectTimeout, final Duration readTimeout) {
        this(baseUrl, connectTimeout, readTimeout, new NoOpCallObserver());
    }

    /**
     * Creates the client, telling the call hook of each attempt.
     *
     * @param baseUrl        {@code CP_BASE_URL}
     * @param connectTimeout the connect timeout
     * @param readTimeout    the read timeout
     * @param observer       the call hook
     */
    public HearingReadClient(final String baseUrl, final Duration connectTimeout, final Duration readTimeout,
                             final CallObserver observer) {
        this.http = new PipelineQueryHttp(baseUrl, connectTimeout, readTimeout, DEPENDENCY, STEP, observer);
    }

    @Override
    public QueryResult<HearingRead> hearing(final UUID hearingId, final UUID submitterId) {
        return http.get("hearing.get.hearing", http.uri(QUERY, hearingId), HEARING_TYPE, submitterId,
                HearingReadClient::hearingRead);
    }

    @Override
    public QueryResult<HearingDraft> draft(final UUID hearingId, final LocalDate day, final UUID submitterId) {
        return http.get("hearing.get-draft-result-v2", http.uri(QUERY + "/{hearingDay}/draft-result", hearingId, day),
                DRAFT_TYPE, submitterId, HearingReadClient::draftAnswer);
    }

    @Override
    public QueryResult<List<ShareLine>> shareResult(final UUID hearingId, final LocalDate day,
                                                    final UUID submitterId) {
        return http.get("hearing.get-share-result-v2", http.uri(QUERY + "/{hearingDay}/share-results", hearingId, day),
                SHARE_TYPE, submitterId, HearingReadClient::shareLines);
    }

    private static HearingRead hearingRead(final JsonNode body) {
        final JsonNode hearing = body.path("hearing");
        if (!hearing.isObject()) {
            throw new UnreadableAnswerException();
        }
        final List<HearingRead.Day> days = new ArrayList<>();
        for (final JsonNode day : array(hearing, "hearingDays")) {
            days.add(new HearingRead.Day(sittingDay(day), JsonFields.isTrue(day, "hasSharedResults")));
        }
        return new HearingRead(uuid(hearing.path("courtCentre"), ID), days,
                JsonFields.isTrue(hearing, "hasSharedResults"), !array(hearing, "courtApplications").isEmpty(),
                targets(hearing));
    }

    @SuppressWarnings("PMD.AvoidInstantiatingObjectsInLoops")
    private static ReadTargets targets(final JsonNode hearing) {
        final List<ReadTargets.CaseTargets> cases = new ArrayList<>();
        for (final JsonNode prosecutionCase : array(hearing, "prosecutionCases")) {
            final List<ReadTargets.DefendantTargets> defendants = new ArrayList<>();
            for (final JsonNode defendant : array(prosecutionCase, "defendants")) {
                final List<UUID> offences = new ArrayList<>();
                for (final JsonNode offence : array(defendant, "offences")) {
                    offences.add(uuid(offence, ID));
                }
                defendants.add(new ReadTargets.DefendantTargets(uuid(defendant, ID),
                        optionalUuid(defendant, "masterDefendantId"), offences));
            }
            cases.add(new ReadTargets.CaseTargets(uuid(prosecutionCase, ID), defendants));
        }
        return new ReadTargets(cases);
    }

    private static HearingDraft draftAnswer(final JsonNode body) {
        return DraftAnswerParser.classify(body);
    }

    /**
     * The share answer's lines. A missing or null {@code resultLines} is unreadable, never "not shared";
     * an empty array is no lines (dev team decision, 23 Dec 2026; 006 tasks.md T013b). A line whose shared date
     * is not exactly {@code yyyy-MM-dd} makes the whole answer unreadable.
     */
    private static List<ShareLine> shareLines(final JsonNode body) {
        if (!body.isObject() || !body.hasNonNull("resultLines")) {
            throw new UnreadableAnswerException();
        }
        final List<ShareLine> lines = new ArrayList<>();
        for (final JsonNode line : array(body, "resultLines")) {
            lines.add(new ShareLine(uuid(line, "resultLineId"), uuid(line, "offenceId"), sharedDate(line),
                    optionalUuid(line.path("delegatedPowers"), "userId")));
        }
        return lines;
    }

    /** The first 10 characters of the sitting day, an ISO date or date-time. */
    private static LocalDate sittingDay(final JsonNode day) {
        final JsonNode sitting = day.path("sittingDay");
        if (!sitting.isString() || sitting.asString().length() < DATE_LENGTH) {
            throw new UnreadableAnswerException();
        }
        return isoDate(sitting.asString().substring(0, DATE_LENGTH));
    }

    /** A line's shared date, the whole text exactly {@code yyyy-MM-dd}; absent or null, the line is not shared. */
    private static LocalDate sharedDate(final JsonNode line) {
        LocalDate shared = null;
        if (line.hasNonNull("sharedDate")) {
            final JsonNode value = line.get("sharedDate");
            // The length first: an ISO date may also have a sign and a year of more than four digits.
            if (!value.isString() || value.asString().length() != DATE_LENGTH) {
                throw new UnreadableAnswerException();
            }
            shared = isoDate(value.asString());
        }
        return shared;
    }

    private static LocalDate isoDate(final String text) {
        try {
            return LocalDate.parse(text);
        } catch (final DateTimeParseException notADate) {
            throw new UnreadableAnswerException();
        }
    }

    /** A field absent or null is empty; present, it must be an array. */
    private static List<JsonNode> array(final JsonNode node, final String field) {
        final JsonNode value = node.get(field);
        if (value != null && !value.isNull() && !value.isArray()) {
            throw new UnreadableAnswerException();
        }
        return JsonFields.array(node, field);
    }

    private static UUID uuid(final JsonNode node, final String field) {
        return JsonFields.uuid(node, field).orElseThrow(UnreadableAnswerException::new);
    }

    /** Absent or null is no value; present, it must be a UUID. */
    private static UUID optionalUuid(final JsonNode node, final String field) {
        return node.hasNonNull(field) ? uuid(node, field) : null;
    }
}

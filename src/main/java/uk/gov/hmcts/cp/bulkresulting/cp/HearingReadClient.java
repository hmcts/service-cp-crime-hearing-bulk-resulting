package uk.gov.hmcts.cp.bulkresulting.cp;

import java.io.Serial;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.cp.hearing.DraftAnswerParser;
import uk.gov.hmcts.cp.bulkresulting.pipeline.HearingRead;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingQueries;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;

/**
 * Hearing's queries for the pipeline's read step, as the submitter (004 contracts/consumed-apis.md,
 * Hearing queries): {@code get.hearing}, {@code get-draft-result-v2} and {@code get-share-result-v2}.
 * Each call carries {@code CJSCPPUID} = the submitter and no correlation id, is one request with the
 * pipeline's connect and read timeouts, and is never retried here: the worker backs off (FR-035).
 *
 * <p>The result is classified by FR-034's query column only: a 2xx is read into what the step needs
 * (anything missing or malformed is unreadable); 401 and 403 are refused; 408, 429, 5xx and every
 * transport failure are unavailable; any other status is rejected. A draft answer is classified by
 * {@link DraftAnswerParser}, the parser the search uses. Logs the dependency, status and elapsed time
 * of a failed call, never an id or a body.</p>
 */
public class HearingReadClient implements HearingQueries {

    /** Short name used in logs. */
    public static final String DEPENDENCY = "hearing";
    private static final Logger LOGGER = LoggerFactory.getLogger(HearingReadClient.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String QUERY = "/hearing-query-api/query/api/rest/hearing/hearings/{hearingId}";
    private static final String HEARING_TYPE = "application/vnd.hearing.get.hearing+json";
    private static final String DRAFT_TYPE = "application/vnd.hearing.get-draft-result-v2+json";
    private static final String SHARE_TYPE = "application/vnd.hearing.get-share-result-v2+json";
    private static final String ID = "id";
    private static final int DATE_LENGTH = 10;
    private static final int HTTP_OK = 200;
    private static final int HTTP_MULTIPLE_CHOICES = 300;
    private static final int HTTP_UNAUTHORIZED = 401;
    private static final int HTTP_FORBIDDEN = 403;
    private static final int HTTP_REQUEST_TIMEOUT = 408;
    private static final int HTTP_TOO_MANY_REQUESTS = 429;
    private static final int HTTP_INTERNAL_SERVER_ERROR = 500;

    private final RestClient restClient;
    private final String baseUrl;

    /**
     * Creates the client.
     *
     * @param baseUrl        {@code CP_BASE_URL}
     * @param connectTimeout the connect timeout
     * @param readTimeout    the read timeout
     */
    // The HttpClient is held by the RestClient for the client's whole lifetime.
    @SuppressWarnings("PMD.CloseResource")
    public HearingReadClient(final String baseUrl, final Duration connectTimeout, final Duration readTimeout) {
        final HttpClient httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .build();
        final JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        this.restClient = RestClient.builder().requestFactory(factory).build();
        this.baseUrl = baseUrl;
    }

    @Override
    public QueryResult<HearingRead> hearing(final UUID hearingId, final UUID submitterId) {
        return get(uri(QUERY, hearingId), HEARING_TYPE, submitterId, HearingReadClient::hearingRead);
    }

    @Override
    public QueryResult<HearingDraft> draft(final UUID hearingId, final LocalDate day, final UUID submitterId) {
        return get(uri(QUERY + "/{hearingDay}/draft-result", hearingId, day), DRAFT_TYPE, submitterId,
                HearingReadClient::draftAnswer);
    }

    @Override
    public QueryResult<List<ShareLine>> shareResult(final UUID hearingId, final LocalDate day,
                                                    final UUID submitterId) {
        return get(uri(QUERY + "/{hearingDay}/share-results", hearingId, day), SHARE_TYPE, submitterId,
                HearingReadClient::shareLines);
    }

    private URI uri(final String path, final Object... variables) {
        return UriComponentsBuilder.fromUriString(baseUrl).path(path).encode()
                .buildAndExpand(variables).toUri();
    }

    private <T> QueryResult<T> get(final URI uri, final String accept, final UUID submitterId,
                                   final Function<JsonNode, T> read) {
        final long started = System.nanoTime();
        QueryResult<T> result;
        try {
            result = restClient.get().uri(uri)
                    .header("Accept", accept)
                    .header("CJSCPPUID", submitterId.toString())
                    .exchange((request, response) -> classify(response.getStatusCode().value(),
                            response.getBody().readAllBytes(), read), true);
        } catch (final ResourceAccessException transportFailure) {
            result = new QueryResult.Unavailable<>(transport(transportFailure));
        }
        if (!(result instanceof QueryResult.Ok)) {
            LOGGER.warn("Dependency {} query failed: {} after {} ms", DEPENDENCY, result,
                    Duration.ofNanos(System.nanoTime() - started).toMillis());
        }
        return result;
    }

    private static <T> QueryResult<T> classify(final int status, final byte[] body,
                                               final Function<JsonNode, T> read) {
        final QueryResult<T> result;
        if (status >= HTTP_OK && status < HTTP_MULTIPLE_CHOICES) {
            result = readBody(body, read);
        } else if (status == HTTP_UNAUTHORIZED || status == HTTP_FORBIDDEN) {
            result = new QueryResult.Refused<>(status);
        } else if (status == HTTP_REQUEST_TIMEOUT || status == HTTP_TOO_MANY_REQUESTS
                || status >= HTTP_INTERNAL_SERVER_ERROR) {
            result = new QueryResult.Unavailable<>("status=" + status);
        } else {
            result = new QueryResult.Rejected<>(status);
        }
        return result;
    }

    /** A 2xx whose body cannot be read, or lacks what the step needs, is unreadable; nothing else is caught. */
    private static <T> QueryResult<T> readBody(final byte[] body, final Function<JsonNode, T> read) {
        QueryResult<T> result;
        try {
            final JsonNode tree = body.length == 0 ? null : MAPPER.readTree(body);
            result = tree == null || tree.isMissingNode() || tree.isNull()
                    ? new QueryResult.Unreadable<>()
                    : new QueryResult.Ok<>(read.apply(tree));
        } catch (final JacksonException | UnreadableAnswerException | CpDependencyException unreadable) {
            result = new QueryResult.Unreadable<>();
        }
        return result;
    }

    /** Only the transport failure's kind is kept: refused, timeout, or any other (a reset). */
    private static String transport(final ResourceAccessException failure) {
        final Throwable cause = failure.getCause();
        final String detail;
        if (cause instanceof ConnectException && !(cause instanceof HttpConnectTimeoutException)) {
            detail = "failure=connection-refused";
        } else if (cause instanceof HttpTimeoutException) {
            detail = "failure=timeout";
        } else {
            detail = "failure=reset";
        }
        return detail;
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

    private static List<ShareLine> shareLines(final JsonNode body) {
        if (!body.isObject()) {
            throw new UnreadableAnswerException();
        }
        final List<ShareLine> lines = new ArrayList<>();
        for (final JsonNode line : array(body, "resultLines")) {
            final LocalDate shared = line.hasNonNull("sharedDate") ? date(line.get("sharedDate")) : null;
            lines.add(new ShareLine(uuid(line, "resultLineId"), uuid(line, "offenceId"), shared,
                    optionalUuid(line.path("delegatedPowers"), "userId")));
        }
        return lines;
    }

    private static LocalDate sittingDay(final JsonNode day) {
        final JsonNode sitting = day.get("sittingDay");
        if (sitting == null || !sitting.isString()) {
            throw new UnreadableAnswerException();
        }
        return date(sitting);
    }

    /** The first 10 characters of an ISO date or date-time. */
    private static LocalDate date(final JsonNode value) {
        final String text = value.isString() ? value.asString() : "";
        if (text.length() < DATE_LENGTH) {
            throw new UnreadableAnswerException();
        }
        try {
            return LocalDate.parse(text.substring(0, DATE_LENGTH));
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

    /** A 2xx that lacks what the step needs. Carries no text from the answer. */
    private static final class UnreadableAnswerException extends RuntimeException {

        @Serial
        private static final long serialVersionUID = 1L;

        private UnreadableAnswerException() {
            super("hearing answered without what the read step needs");
        }
    }
}

package uk.gov.hmcts.cp.bulkresulting.cp;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;

/**
 * One pipeline query as the submitter (004 FR-034, query column), shared by the pipeline's query
 * clients: {@code CJSCPPUID} = the submitter and no correlation id, one request with the pipeline's
 * connect and read timeouts, never retried here (the worker backs off, FR-035).
 *
 * <p>A 2xx is read into what the step needs (anything missing or malformed is unreadable); 401 and
 * 403 are refused; 408, 429, 5xx and every transport failure are unavailable; any other status is
 * rejected. Logs the dependency, status and elapsed time of a failed call, never an id or a body.
 * A call whose thread is interrupted when it fails (abandoned by its caller, as 006's reconcile read
 * pool interrupts a read still open as a run ends) is classified the same, but writes no line and tells
 * the call hook nothing, its interrupt flag left set; this holds for a failed status or an unreadable 2xx
 * the dependency did send, as 006's reconcile reader treats its own line. A used answer always records
 * its attempt, interrupted or not.</p>
 */
final class PipelineQueryHttp {

    private static final Logger LOGGER = LoggerFactory.getLogger(PipelineQueryHttp.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final int HTTP_OK = 200;
    private static final int HTTP_MULTIPLE_CHOICES = 300;
    private static final int HTTP_UNAUTHORIZED = 401;
    private static final int HTTP_FORBIDDEN = 403;
    private static final int HTTP_REQUEST_TIMEOUT = 408;
    private static final int HTTP_TOO_MANY_REQUESTS = 429;
    private static final int HTTP_INTERNAL_SERVER_ERROR = 500;

    private final RestClient restClient;
    private final String baseUrl;
    private final String dependency;
    private final String step;
    private final CallObserver observer;

    /**
     * Creates the caller, on its own JDK client that never follows a redirect.
     *
     * @param baseUrl        {@code CP_BASE_URL}
     * @param connectTimeout the connect timeout
     * @param readTimeout    the read timeout
     * @param dependency     the dependency's short name, for the log
     * @param step           the pipeline step the queries serve, for the call hook
     * @param observer       the call hook, told of each attempt
     */
    // The HttpClient is held by the RestClient for the caller's whole lifetime.
    /* default */ @SuppressWarnings("PMD.CloseResource")
    PipelineQueryHttp(final String baseUrl, final Duration connectTimeout, final Duration readTimeout,
                                    final String dependency, final String step, final CallObserver observer) {
        final HttpClient httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .build();
        final JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        this.restClient = RestClient.builder().requestFactory(factory).build();
        this.baseUrl = baseUrl;
        this.dependency = dependency;
        this.step = step;
        this.observer = observer;
    }

    /**
     * The URI of a path under {@code CP_BASE_URL}.
     *
     * @param path      the path, with {@code {name}} variables
     * @param variables the variables, in order
     * @return the URI, encoded
     */
    /* default */ URI uri(final String path, final Object... variables) {
        return UriComponentsBuilder.fromUriString(baseUrl).path(path).encode()
                .buildAndExpand(variables).toUri();
    }

    /**
     * The URI of a path under {@code CP_BASE_URL} with query parameters, each value encoded where the
     * query needs it (a comma between ids is kept).
     *
     * @param path  the path, with no variables
     * @param query the parameters, in order
     * @return the URI, encoded
     */
    /* default */ URI uri(final String path, final Map<String, String> query) {
        final UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(baseUrl).path(path);
        query.forEach(builder::queryParam);
        return builder.build().encode().toUri();
    }

    /**
     * One GET as the submitter, classified by FR-034's query column.
     *
     * @param operation   the CP action name, for the call hook
     * @param uri         the URI
     * @param accept      the exact media type
     * @param submitterId the submitter
     * @param read        reads a 2xx body; throws {@link UnreadableAnswerException} for one lacking what is needed
     * @param <T>         what a usable answer holds
     * @return the result
     */
    /* default */ <T> QueryResult<T> get(final String operation, final URI uri, final String accept,
                                         final UUID submitterId, final Function<JsonNode, T> read) {
        final long started = System.nanoTime();
        final List<Integer> answered = new ArrayList<>(1);
        QueryResult<T> result;
        try {
            result = restClient.get().uri(uri)
                    .header("Accept", accept)
                    .header("CJSCPPUID", submitterId.toString())
                    .exchange((request, response) -> {
                        final int status = response.getStatusCode().value();
                        final byte[] body = response.getBody().readAllBytes();
                        answered.add(status);
                        return classify(status, body, read);
                    }, true);
        } catch (final ResourceAccessException transportFailure) {
            result = new QueryResult.Unavailable<>(transport(transportFailure));
        }
        final Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
        final boolean failed = !(result instanceof QueryResult.Ok);
        // A failed call whose thread is interrupted was abandoned by its caller (006's read pool closed as a
        // run ends): it says nothing about the dependency, so no line and no attempt; the flag stays set.
        if (!failed || !Thread.currentThread().isInterrupted()) {
            if (failed) {
                LOGGER.warn("Dependency {} query failed: {} after {} ms", dependency, result, elapsed.toMillis());
            }
            final Integer status = answered.isEmpty() ? null : answered.getFirst();
            observer.attemptEnded(CallAttempts.attempt(dependency, operation, step, status,
                    result instanceof QueryResult.Unreadable, result instanceof QueryResult.Unavailable<T> unavailable
                            ? unavailable.detail() : null, elapsed));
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
}

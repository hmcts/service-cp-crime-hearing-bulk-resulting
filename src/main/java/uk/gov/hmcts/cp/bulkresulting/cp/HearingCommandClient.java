package uk.gov.hmcts.cp.bulkresulting.cp;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.pipeline.AttendanceCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CallResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingCommands;

/**
 * Hearing's commands, as the submitter (004 contracts/consumed-apis.md). Each call carries
 * {@code CJSCPPUID} = the batch's submitter and {@code CPPCLIENTCORRELATIONID} = the command's id, over
 * HTTP/1.1 with the body serialised before the call and an exact {@code Content-Length}; connect 2 s,
 * read 15 s, no retry in process. The call's result is returned for the worker to classify (FR-034):
 * a connection refused or a connect timeout is the only failure shown not to have reached hearing.
 */
public class HearingCommandClient implements HearingCommands {

    /** Short name used in logs. */
    public static final String DEPENDENCY = "hearing";
    private static final Logger LOGGER = LoggerFactory.getLogger(HearingCommandClient.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String ATTENDANCE_PATH = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final MediaType ATTENDANCE_TYPE =
            MediaType.parseMediaType("application/vnd.hearing.update-defendant-attendance-on-hearing-day+json");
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
    public HearingCommandClient(final String baseUrl, final Duration connectTimeout, final Duration readTimeout) {
        final HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .build();
        final JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        this.restClient = RestClient.builder().requestFactory(factory).build();
        this.baseUrl = baseUrl;
    }

    @Override
    public CallResult attendance(final AttendanceCommand command) {
        final Map<String, Object> attendanceDay = new LinkedHashMap<>();
        attendanceDay.put("day", command.day().toString());
        attendanceDay.put("attendanceType", command.attendance().name());
        final Map<String, Object> body = new LinkedHashMap<>();
        body.put("hearingId", command.hearingId().toString());
        body.put("defendantId", command.defendantId().toString());
        body.put("attendanceDay", attendanceDay);
        final byte[] bytes = MAPPER.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        return post(URI.create(baseUrl + ATTENDANCE_PATH), ATTENDANCE_TYPE, bytes, command);
    }

    private CallResult post(final URI uri, final MediaType contentType, final byte[] body,
                            final AttendanceCommand command) {
        final long started = System.nanoTime();
        CallResult result;
        try {
            final int status = restClient.post()
                    .uri(uri)
                    .contentType(contentType)
                    .contentLength(body.length)
                    .header("CJSCPPUID", command.submitterId().toString())
                    .header("CPPCLIENTCORRELATIONID", command.correlationId())
                    .body(body)
                    .exchange((request, response) -> response.getStatusCode().value(), true);
            result = classify(status);
        } catch (final ResourceAccessException transportFailure) {
            result = transport(transportFailure);
        }
        if (!(result instanceof CallResult.Accepted)) {
            LOGGER.warn("Dependency {} command failed: {} after {} ms", DEPENDENCY, describe(result),
                    Duration.ofNanos(System.nanoTime() - started).toMillis());
        }
        return result;
    }

    private static CallResult classify(final int status) {
        final CallResult result;
        if (status >= HTTP_OK && status < HTTP_MULTIPLE_CHOICES) {
            result = new CallResult.Accepted();
        } else if (status == HTTP_UNAUTHORIZED || status == HTTP_FORBIDDEN) {
            result = new CallResult.Refused(status);
        } else if (status == HTTP_REQUEST_TIMEOUT || status == HTTP_TOO_MANY_REQUESTS
                || status >= HTTP_INTERNAL_SERVER_ERROR) {
            result = new CallResult.Uncertain("status=" + status);
        } else {
            result = new CallResult.Rejected(status);
        }
        return result;
    }

    /** Only a refused connection or a connect timeout is shown not sent; any other failure may have been. */
    private static CallResult transport(final ResourceAccessException failure) {
        final Throwable cause = failure.getCause();
        final CallResult result;
        if (cause instanceof HttpConnectTimeoutException) {
            result = new CallResult.NotSent("failure=timeout");
        } else if (cause instanceof ConnectException) {
            result = new CallResult.NotSent("failure=connection-refused");
        } else if (cause instanceof HttpTimeoutException) {
            result = new CallResult.Uncertain("failure=timeout");
        } else {
            result = new CallResult.Uncertain("failure=reset");
        }
        return result;
    }

    private static String describe(final CallResult result) {
        final String described;
        if (result instanceof CallResult.Uncertain uncertain) {
            described = "uncertain " + uncertain.detail();
        } else if (result instanceof CallResult.NotSent notSent) {
            described = "not sent " + notSent.detail();
        } else if (result instanceof CallResult.Refused refused) {
            described = "refused status=" + refused.status();
        } else if (result instanceof CallResult.Rejected rejected) {
            described = "rejected status=" + rejected.status();
        } else {
            described = "accepted";
        }
        return described;
    }
}

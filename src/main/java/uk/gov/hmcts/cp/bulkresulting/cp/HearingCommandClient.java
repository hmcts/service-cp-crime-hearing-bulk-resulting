package uk.gov.hmcts.cp.bulkresulting.cp;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.pipeline.AttendanceCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CallResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SaveCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SendWindow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingCommands;

/**
 * Hearing's commands, as the submitter (004 contracts/consumed-apis.md): the save and the share
 * ({@code POST /hearings/{hearingId}/{hearingDay}}, their bodies by {@link DraftBody} and {@link ShareBody})
 * and the attendance ({@code POST /hearings}). Each call carries
 * {@code CJSCPPUID} = the batch's submitter and {@code CPPCLIENTCORRELATIONID} = the command's id; the
 * body is serialised here and sent by {@link GuardedCommandClient} over HTTP/1.1 with an exact
 * {@code Content-Length} behind the write guard; connect 2 s, read 15 s, no retry in process. The
 * call's result is returned for the worker to classify (FR-034).
 */
public class HearingCommandClient implements HearingCommands {

    /** Short name used in logs. */
    public static final String DEPENDENCY = "hearing";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String HEARINGS_PATH = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final String SHARE_TYPE = "application/vnd.hearing.shared-results+json";
    private static final String SAVE_TYPE = "application/vnd.hearing.save-draft-result-v2+json";
    private static final String ATTENDANCE_TYPE = "application/vnd.hearing.update-defendant-attendance-on-hearing-day+json";

    private final GuardedCommandClient transport;
    private final String baseUrl;

    /**
     * Creates the client.
     *
     * @param baseUrl        {@code CP_BASE_URL}
     * @param connectTimeout the connect timeout
     * @param readTimeout    the read timeout
     */
    public HearingCommandClient(final String baseUrl, final Duration connectTimeout, final Duration readTimeout) {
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
    public HearingCommandClient(final String baseUrl, final Duration connectTimeout, final Duration readTimeout,
                                final CallObserver observer) {
        this(baseUrl, new GuardedCommandClient(connectTimeout, readTimeout, observer));
    }

    /**
     * Creates the client on a given transport: the service builds it with the constructors above; a
     * fault suite passes a transport that holds a request after the write guard.
     *
     * @param baseUrl   {@code CP_BASE_URL}
     * @param transport the guarded transport
     */
    public HearingCommandClient(final String baseUrl, final GuardedCommandClient transport) {
        this.transport = transport;
        this.baseUrl = baseUrl;
    }

    @Override
    public CallResult attendance(final AttendanceCommand command, final SendWindow window) {
        final Map<String, Object> attendanceDay = new LinkedHashMap<>();
        attendanceDay.put("day", command.day().toString());
        attendanceDay.put("attendanceType", command.attendance().name());
        final Map<String, Object> body = new LinkedHashMap<>();
        body.put("hearingId", command.hearingId().toString());
        body.put("defendantId", command.defendantId().toString());
        body.put("attendanceDay", attendanceDay);
        final byte[] bytes = MAPPER.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        return transport.post("hearing.update-defendant-attendance-on-hearing-day", "att",
                URI.create(baseUrl + HEARINGS_PATH), ATTENDANCE_TYPE,
                Map.of("CJSCPPUID", command.submitterId().toString(),
                        "CPPCLIENTCORRELATIONID", command.correlationId()), bytes, window);
    }

    @Override
    public CallResult share(final ShareCommand command, final SendWindow window) {
        return transport.post("hearing.share-days-results", "share",
                URI.create(baseUrl + HEARINGS_PATH + "/" + command.hearingId() + "/" + command.hearingDay()),
                SHARE_TYPE, Map.of("CJSCPPUID", command.submitterId().toString(),
                        "CPPCLIENTCORRELATIONID", command.correlationId()),
                ShareBody.json(command).getBytes(StandardCharsets.UTF_8), window);
    }

    /** The save of the day's draft, in the hearing user interface's uncompressed form ({@link DraftBody}). */
    @Override
    public CallResult save(final SaveCommand command, final SendWindow window) {
        return transport.post("hearing.save-draft-result-v2", "save",
                URI.create(baseUrl + HEARINGS_PATH + "/" + command.hearingId() + "/" + command.hearingDay()),
                SAVE_TYPE, Map.of("CJSCPPUID", command.submitterId().toString(),
                        "CPPCLIENTCORRELATIONID", command.correlationId()),
                DraftBody.json(command).getBytes(StandardCharsets.UTF_8), window);
    }
}

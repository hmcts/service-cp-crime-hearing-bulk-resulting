package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 004 SC-009 (FR-019, FR-042, FR-043): marker values planted in personal data flow through the
 * pipeline, through the poller, the worker, the row store, reference data's notepad parse and
 * hearing's reads and commands (WireMock), with dispatch {@code unguarded}: defendants' names, dates
 * of birth, case URNs and account numbers in hearing's answers, the clerk's name and a prompt value
 * in the stored batch, and the same markers in the bodies of hearing's and reference data's refusals,
 * failures and unreadable answers. No log line from any logger (message, arguments, MDC, key-value
 * pairs and the throwable chain, the service's loggers at TRACE), no failure detail, no metric tag
 * and no span (name, attributes, events, links and status of every span the process ends) holds a
 * marker, a user id, a defendant id or an attendance's correlation id as sent; the row holds
 * nothing of hearing's answers beyond the ids FR-019 names and the version FR-021 reads. The clerk's
 * name and the prompt value stay only where 003 stores them (the batch's {@code court_clerk} and
 * {@code template}) and in the commands sent. One worker per poll: the runs follow one another, so the
 * batch's final moves never wait on each other's lock of the batch row (that is not this suite's subject).
 * A row that backs off is not due again within a test (10-minute back-off), so which row a poll claims
 * never depends on how long the test has taken. Neither the bulkId nor a batch reference is a metric tag
 * or in a span; where 003 withholds the bulkId, log lines carry the batch's {@code batch_ref} instead.
 * Every fixture is synthetic: the names below are
 * invented markers, not people.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.pipeline.dispatch=unguarded", "bulkresulting.pipeline.poll-interval=1h",
    "bulkresulting.pipeline.workers=1", "bulkresulting.pipeline.backoff-steps=10m",
    "bulkresulting.pipeline.backoff-repeat=10m"})
@Import({ControlledTicker.Configuration.class, CapturedSpans.Configuration.class})
class PrivacyIT {

    private static final String COMMANDS = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final String QUERY = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String BULK_PERMISSION = """
            {"groups": [], "permissions": [{"object": "Bulk resulting for Enforcement", "action": "Home page link"}]}""";
    private static final String STATUS = "status";
    private static final String STEP = "step";
    private static final String FAILURE_CODE = "failure_code";
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final Duration PATIENCE = Duration.ofSeconds(15);
    private static final Duration QUIET = Duration.ofMillis(250);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final UUID BULK = PipelineRows.BULK;
    private static final UUID USER = PipelineRows.USER;
    /** The batch's telemetry reference where 003 withholds the bulkId (003 FR-033a). */
    private static final UUID BATCH_REF = UUID.fromString("b7000000-0000-4000-8000-000000000044");
    private static final String DAY = PipelineRows.DAY;
    private static final UUID CLERK = UUID.fromString("70000000-0000-4000-8000-000000000044");
    private static final UUID C1 = UUID.fromString("c0000000-0000-4000-8000-000000000001");
    private static final UUID C2 = UUID.fromString("c0000000-0000-4000-8000-000000000002");
    private static final UUID D1 = PipelineRows.D1;
    private static final UUID D2 = PipelineRows.D2;
    private static final UUID M2 = UUID.fromString("d1000000-0000-4000-8000-000000000002");
    private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    private static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000002");
    private static final String DEFINITION = "20000000-0000-4000-8000-000000000001";

    /** Personal data in hearing's answers: invented markers. */
    private static final String FORENAME = "Synthetic-Forename-Pzk";
    private static final String SURNAME = "Synthetic-Surname-Pzk";
    private static final String ORGANISATION = "Synthetic-Organisation-Pzk";
    private static final String DATE_OF_BIRTH = "1901-02-03";
    private static final String URN = "SYNTHURN0044";
    private static final String ACCOUNT = "SYNTHACC0044";
    private static final String ADDRESS = "Synthetic-Address-Line-Pzk";
    private static final String OFFENCE_TITLE = "SYNTHETIC-OFFENCE-TITLE-Pzk";
    /** Bodies of refusals and failures, and draft lines' free text. */
    private static final String BODY_MARKER = "SYNTHETIC-BODY-MARKER-Pzk";
    /** The clerk profile and a prompt value 003 stores; sent in the commands, never logged. */
    private static final String CLERK_FORENAME = "Synthetic-ClerkForename-Pzk";
    private static final String CLERK_SURNAME = "Synthetic-ClerkSurname-Pzk";
    private static final String PROMPT_VALUE = "SYNTHETIC-PROMPT-VALUE-Pzk";
    private static final List<String> PERSONAL = List.of(FORENAME, SURNAME, ORGANISATION, DATE_OF_BIRTH, URN,
            ACCOUNT, ADDRESS, OFFENCE_TITLE, BODY_MARKER);
    private static final List<String> STORED_BY_003 = List.of(CLERK_FORENAME, CLERK_SURNAME, PROMPT_VALUE);
    /** The keys FR-019 lets the row keep of hearing's answer. */
    private static final Set<String> READ_TARGET_KEYS =
            Set.of("caseId", "defendants", "defendantId", "masterDefendantId", "offenceIds");
    /**
     * {@code failure_detail}: {@code key=value} pairs of FR-042's step, dependency and status or failure
     * kind only. (An outcome event's rejection adds {@code attempt} and {@code event}; none is applied here.)
     */
    private static final Pattern DETAIL = Pattern.compile(
            "(step|dependency|status|failure)=[A-Za-z0-9_.-]+(;(step|dependency|status|failure)=[A-Za-z0-9_.-]+)*");

    /** One line with a free-text prompt, its value a marker. */
    private static final String TEMPLATE = """
            [{"lineId": "10000000-0000-4000-8000-000000000001", "childLineIds": [],
              "resultDefinitionId": "%s", "shortCode": "WDN", "resultLabel": "Synthetic withdrawn",
              "level": "OFFENCE", "category": "F",
              "prompts": [{"id": "30000000-0000-4000-8000-000000000001", "promptRef": "reasonText",
                           "label": "Reason", "value": "%s"}]}]""".formatted(DEFINITION, PROMPT_VALUE);
    private static final String NOTEPAD_ANSWER = """
            {"originalText": "WDN", "resultDefinitionId": "%s", "shortCode": "wdn",
             "resultDefinitionGroup": "Synthetic group",
             "promptChoices": [{"code": "30000000-0000-4000-8000-000000000001", "promptRef": "reasonText",
                                "label": "Reason", "type": "TXT"}],
             "childResultDefinitions": []}""".formatted(DEFINITION);
    private static final String CLERK_PROFILE = """
            {"userId": "%s", "firstName": "%s", "lastName": "%s"}""".formatted(CLERK, CLERK_FORENAME, CLERK_SURNAME);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions());

    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private PipelinePoller poller;
    @Autowired
    private ControlledTicker ticker;
    @Autowired
    private MeterRegistry meters;
    @Autowired
    private CapturedSpans spans;
    @Autowired
    private ObservationRegistry observations;

    @BeforeAll
    static void startWireMock() {
        WIREMOCK.start();
    }

    @AfterAll
    static void stopWireMock() {
        WIREMOCK.stop();
    }

    @DynamicPropertySource
    static void cpBaseUrl(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> baseUrl(WIREMOCK));
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
        WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(okJson(BULK_PERMISSION)));
        notepad(okJson(NOTEPAD_ANSWER));
        // Each test's batch has the same id: the notepad answers held for the last test's batch are let go.
        ticker.advance(Duration.ofHours(1));
        PipelineRows.clear(jdbc);
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
        spans.clear();
        jdbc.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode)
                        VALUES (:b, :u, 'hash', '11111111-1111-4111-8111-111111111111', CAST(:d AS date),
                                CAST(:d AS date), CAST(:t AS jsonb), 'IN_PERSON', CAST(:c AS jsonb), 'IN_PROGRESS',
                                1, 'enforce')""")
                .param("b", BULK).param("u", USER).param("d", DAY).param("t", TEMPLATE).param("c", CLERK_PROFILE)
                .update();
    }

    // ---------------------------------------------------------------- fixtures

    private static void notepad(final ResponseDefinitionBuilder answer) {
        WIREMOCK.stubFor(get(urlPathEqualTo(PipelineRows.DEFINITIONS_PATH))
                .withQueryParam("originalText", equalTo("WDN")).willReturn(answer));
    }

    /** Hearing's answer with the defendants' personal data, as {@code get.hearing} carries it. */
    private static String hearingWithPersonalData(final UUID hearing) {
        return """
                {"hearing": {"id": "%1$s", "courtCentre": {"id": "11111111-1111-4111-8111-111111111111"},
                  "hasSharedResults": false,
                  "hearingDays": [{"sittingDay": "%2$sT10:00:00.000Z", "hasSharedResults": false}],
                  "courtApplications": [], "prosecutionCases": [
                    {"id": "%3$s", "prosecutionCaseIdentifier": {"caseURN": "%4$s"},
                     "defendants": [{"id": "%5$s", "accountNumber": "%6$s",
                       "personDefendant": {"personDetails": {"firstName": "%7$s", "lastName": "%8$s",
                         "dateOfBirth": "%9$s", "address": {"address1": "%10$s"}}},
                       "offences": [{"id": "%11$s", "offenceTitle": "%12$s"}]}]},
                    {"id": "%13$s", "prosecutionCaseIdentifier": {"caseURN": "%4$s"},
                     "defendants": [{"id": "%14$s", "masterDefendantId": "%15$s",
                       "legalEntityDefendant": {"organisation": {"name": "%16$s"}},
                       "offences": [{"id": "%17$s", "offenceTitle": "%12$s"}]}]}]}}"""
                .formatted(hearing, DAY, C1, URN, D1, ACCOUNT, FORENAME, SURNAME, DATE_OF_BIRTH, ADDRESS, O1,
                        OFFENCE_TITLE, C2, D2, M2, ORGANISATION, O2);
    }

    private static void eligible(final UUID hearing) {
        WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + hearing)).willReturn(okJson(hearingWithPersonalData(hearing))));
        WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + hearing + "/" + DAY + "/draft-result"))
                .willReturn(okJson("{\"targets\": []}")));
    }

    private static ResponseDefinitionBuilder failing(final int status) {
        return aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody("""
                {"error": "%s", "defendant": "%s %s", "dateOfBirth": "%s", "caseURN": "%s", "account": "%s"}"""
                .formatted(BODY_MARKER, FORENAME, SURNAME, DATE_OF_BIRTH, URN, ACCOUNT));
    }

    /** The save and share at the hearing's path; the attendance at {@code POST /hearings}, the hearing in its body. */
    private static void commandsAnswer(final UUID hearing, final ResponseDefinitionBuilder answer) {
        WIREMOCK.stubFor(post(urlPathMatching(COMMANDS + "/" + hearing + "(/.*)?")).willReturn(answer));
        WIREMOCK.stubFor(post(urlPathEqualTo(COMMANDS)).withRequestBody(containing(hearing.toString()))
                .willReturn(answer));
    }

    private void pending(final UUID hearing) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, next_attempt_at)
                        VALUES (:b, :h, 'PENDING', now() - interval '1 second')""")
                .param("b", BULK).param("h", hearing).update();
    }

    private static String targets() {
        return """
                [{"caseId": "%s", "defendants": [{"defendantId": "%s", "offenceIds": ["%s"]}]},
                 {"caseId": "%s", "defendants": [{"defendantId": "%s", "masterDefendantId": "%s",
                                                  "offenceIds": ["%s"]}]}]"""
                .formatted(C1, D1, O1, C2, D2, M2, O2);
    }

    /** A row the read step recorded at READ, its re-check passed, due at once; then any further columns. */
    private void atRead(final UUID hearing, final String extra) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, read_targets,
                                                            version_read, recheck_passed_at, next_attempt_at)
                        VALUES (:b, :h, 'IN_PROGRESS', 'READ', 1, CAST(:t AS jsonb), 0, now(),
                                now() - interval '1 second')""")
                .param("b", BULK).param("h", hearing).param("t", targets()).update();
        if (!extra.isEmpty()) {
            jdbc.sql("UPDATE bulk_resulting_hearing SET " + extra + " WHERE hearing_id = :h").param("h", hearing)
                    .update();
        }
    }

    private static String attendanceId(final UUID hearing, final UUID defendant) {
        return BULK + ":" + hearing + ":" + DAY + ":1:att:" + defendant;
    }

    // ---------------------------------------------------------------- reads

    private Map<String, Object> row(final UUID hearing) {
        return jdbc.sql("""
                        SELECT status, step, failure_code, failure_detail
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    private String failureDetail(final UUID hearing) {
        return jdbc.sql("SELECT failure_detail FROM bulk_resulting_hearing WHERE hearing_id = :h")
                .param("h", hearing).query(String.class).single();
    }

    private List<String> tableText(final String table) {
        return jdbc.sql("SELECT to_jsonb(t)::text FROM " + table + " t").query(String.class).list();
    }

    /** The batch without the three columns 003 stores the submitter, the clerk's profile and the template in. */
    private List<String> batchOutsideWhat003Stores() {
        return jdbc.sql("SELECT (to_jsonb(b) - 'court_clerk' - 'template' - 'created_by')::text FROM bulk_resulting b")
                .query(String.class).list();
    }

    private List<String> failureDetails() {
        return jdbc.sql("SELECT failure_detail FROM bulk_resulting_hearing WHERE failure_detail IS NOT NULL")
                .query(String.class).list();
    }

    private List<String> metricTags() {
        return meters.getMeters().stream().flatMap(meter -> meter.getId().getTags().stream())
                .map(Tag::getValue).toList();
    }

    private Set<String> readTargetKeys() {
        final Set<String> keys = new TreeSet<>();
        jdbc.sql("SELECT read_targets::text FROM bulk_resulting_hearing WHERE read_targets IS NOT NULL")
                .query(String.class).list().forEach(text -> collectKeys(MAPPER.readTree(text), keys));
        return keys;
    }

    private static void collectKeys(final JsonNode node, final Set<String> keys) {
        if (node.isObject()) {
            node.properties().forEach(entry -> {
                keys.add(entry.getKey());
                collectKeys(entry.getValue(), keys);
            });
        } else if (node.isArray()) {
            node.forEach(element -> collectKeys(element, keys));
        }
    }

    private static List<LoggedRequest> commandsSent() {
        return WIREMOCK.findAll(postRequestedFor(urlPathMatching(COMMANDS + "(/.*)?")));
    }

    /**
     * Runs the block with the service's loggers at TRACE, and returns each line the process logged
     * meanwhile, on any thread: message, arguments, MDC, key-value pairs and the throwable chain.
     */
    private static List<String> logged(final Runnable block) {
        final ListAppender<ILoggingEvent> appender = new CapturedLogs.MdcFixingAppender();
        final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        final Logger service = (Logger) LoggerFactory.getLogger("uk.gov.hmcts.cp.bulkresulting");
        final Level level = service.getLevel();
        appender.start();
        root.addAppender(appender);
        service.setLevel(Level.TRACE);
        try {
            block.run();
            final AtomicInteger seen = new AtomicInteger(-1);
            await().atMost(PATIENCE).pollInterval(QUIET).until(() -> {
                final int now = lines(appender);
                return seen.getAndSet(now) == now;
            });
            synchronized (appender) {
                return appender.list.stream().map(PrivacyIT::everything).toList();
            }
        } finally {
            service.setLevel(level);
            root.detachAppender(appender);
        }
    }

    private static int lines(final ListAppender<ILoggingEvent> appender) {
        // AppenderBase appends while holding the appender's own lock.
        synchronized (appender) {
            return appender.list.size();
        }
    }

    private static String everything(final ILoggingEvent event) {
        final StringBuilder line = new StringBuilder(event.getFormattedMessage()).append(' ')
                .append(event.getMDCPropertyMap());
        if (event.getArgumentArray() != null) {
            for (final Object argument : event.getArgumentArray()) {
                line.append(' ').append(argument);
            }
        }
        if (event.getKeyValuePairs() != null) {
            line.append(' ').append(event.getKeyValuePairs());
        }
        for (IThrowableProxy cause = event.getThrowableProxy(); cause != null; cause = cause.getCause()) {
            line.append(' ').append(cause.getClassName()).append(": ").append(cause.getMessage());
        }
        return line.toString();
    }

    /** Polls a few times, as the scheduler would, letting each run's after-commit work finish. */
    private void polls(final int times) {
        for (int poll = 0; poll < times; poll++) {
            poller.poll();
        }
    }

    private void assertNothingIdentifying(final List<String> lines, final String what) {
        final String all = String.join("\n", lines);
        assertThat(all).as(what + ": personal data and bodies").doesNotContain(PERSONAL.toArray(String[]::new));
        assertThat(all).as(what + ": the clerk's name and the prompt value")
                .doesNotContain(STORED_BY_003.toArray(String[]::new));
        assertThat(all).as(what + ": user ids").doesNotContain(USER.toString(), CLERK.toString());
    }

    private void assertStoredLoggedAndMeasured(final List<String> logs, final List<UUID> hearings) {
        assertNothingIdentifying(tableText("bulk_resulting_hearing"), "rows");
        assertNothingIdentifying(batchOutsideWhat003Stores(), "the batch outside created_by, court_clerk and template");
        for (final String table : List.of("bulk_inflight", "bulk_draft_owner", "bulk_event_inbox")) {
            assertNothingIdentifying(tableText(table), table);
        }
        assertThat(readTargetKeys()).as("FR-019: the row keeps the case, defendant, master defendant and offence "
                + "ids only").isSubsetOf(READ_TARGET_KEYS);
        assertThat(failureDetails()).as("failure details: the fixed keys only")
                .allSatisfy(detail -> assertThat(detail).matches(DETAIL)
                        .doesNotContain(D1.toString(), D2.toString(), USER.toString()));
        assertNothingIdentifying(logs, "log lines");
        final List<String> attendanceIds = new ArrayList<>();
        hearings.forEach(hearing -> {
            attendanceIds.add(attendanceId(hearing, D1));
            attendanceIds.add(attendanceId(hearing, D2));
        });
        assertThat(String.join("\n", logs)).as("log lines: no defendant id, no attendance correlation id as sent")
                .doesNotContain(D1.toString(), D2.toString(), M2.toString())
                .doesNotContain(attendanceIds.toArray(String[]::new));
        assertNothingIdentifying(metricTags(), "metric tags");
        assertThat(String.join("\n", metricTags())).as("metric tags: no bulkId, defendant id, hearing id or correlation id")
                .doesNotContain(BULK.toString(), BATCH_REF.toString())
                .doesNotContain(D1.toString(), D2.toString(), M2.toString())
                .doesNotContain(hearings.stream().map(UUID::toString).toArray(String[]::new));
        final List<String> spanLines = spans.lines();
        assertNothingIdentifying(spanLines, "spans");
        assertThat(String.join("\n", spanLines)).as("spans: no bulkId, defendant id or attendance correlation id as sent")
                .doesNotContain(BULK.toString(), BATCH_REF.toString())
                .doesNotContain(D1.toString(), D2.toString(), M2.toString())
                .doesNotContain(attendanceIds.toArray(String[]::new));
    }

    // ---------------------------------------------------------------- the journey

    @Test
    @DisplayName("Read, save, attendance and share with personal data in hearing's answers: none stored or logged")
    void a_journey_with_personal_data_in_hearings_answers_should_store_and_log_none_of_it() {
        final UUID hearing = UUID.randomUUID();
        eligible(hearing);
        commandsAnswer(hearing, aResponse().withStatus(202));
        pending(hearing);

        final List<String> logs = logged(() -> {
            poller.poll();
            assertThat(row(hearing)).as("read").containsEntry(STEP, "READ");
            poller.poll();
            assertThat(row(hearing)).as("saved").containsEntry(STEP, "DRAFT_SENT");
            PipelineRows.saved(jdbc, hearing);
            poller.poll();
            PipelineRows.confirm(jdbc, hearing, D1);
            poller.poll();
            PipelineRows.confirm(jdbc, hearing, D2);
            poller.poll();
        });

        assertThat(row(hearing)).containsEntry(STATUS, IN_PROGRESS).containsEntry(STEP, "SHARE_SENT");
        final List<LoggedRequest> sent = commandsSent();
        assertThat(sent).extracting(request -> request.getHeader("CPPCLIENTCORRELATIONID")).hasSize(4)
                .contains(attendanceId(hearing, D1), attendanceId(hearing, D2));
        assertThat(sent.getFirst().getBodyAsString()).as("the planted prompt value reaches the save")
                .contains(PROMPT_VALUE);
        assertThat(sent.getLast().getBodyAsString()).as("the planted clerk's name reaches the share")
                .contains(CLERK_FORENAME, CLERK_SURNAME, PROMPT_VALUE);
        assertThat(jdbc.sql("SELECT read_targets::text FROM bulk_resulting_hearing WHERE hearing_id = :h")
                .param("h", hearing).query(String.class).single())
                .as("the scan reads the ids FR-019 keeps").contains(C1.toString(), D1.toString(), M2.toString());
        assertStoredLoggedAndMeasured(logs, List.of(hearing));
    }

    @Test
    @DisplayName("A batch whose bulkId 003 withholds: log lines carry its batch_ref, never the bulkId")
    void a_journey_of_a_batch_with_a_batch_ref_should_log_the_batch_ref_and_never_the_bulk_id() {
        jdbc.sql("UPDATE bulk_resulting SET batch_ref = :r WHERE bulk_id = :b").param("r", BATCH_REF)
                .param("b", BULK).update();
        final UUID hearing = UUID.randomUUID();
        eligible(hearing);
        commandsAnswer(hearing, aResponse().withStatus(202));
        pending(hearing);

        final List<String> logs = logged(() -> {
            poller.poll();
            poller.poll();
            PipelineRows.saved(jdbc, hearing);
            poller.poll();
        });

        assertThat(row(hearing)).containsEntry(STATUS, IN_PROGRESS).containsEntry(STEP, "ATTENDANCE_SENT");
        final String all = String.join("\n", logs);
        assertThat(all).as("log lines name the batch by its batch_ref").contains(BATCH_REF.toString());
        assertThat(all).as("log lines: the withheld bulkId").doesNotContain(BULK.toString());
        assertStoredLoggedAndMeasured(logs, List.of(hearing));
    }

    @Test
    @DisplayName("A batch whose bulkId is not withheld: log lines carry the bulkId")
    void a_journey_of_a_batch_without_a_batch_ref_should_log_the_bulk_id() {
        final UUID hearing = UUID.randomUUID();
        eligible(hearing);
        pending(hearing);

        final List<String> logs = logged(() -> poller.poll());

        assertThat(row(hearing)).containsEntry(STEP, "READ");
        assertThat(String.join("\n", logs)).as("log lines name the batch by its bulkId")
                .contains(BULK.toString()).doesNotContain(BATCH_REF.toString());
        assertStoredLoggedAndMeasured(logs, List.of(hearing));
    }

    // ---------------------------------------------------------------- failures

    @Test
    @DisplayName("Refusals, rejections, failures and unreadable answers carrying personal data: none stored or logged")
    void failures_whose_bodies_carry_personal_data_should_store_and_log_none_of_it() {
        final UUID readRejected = UUID.randomUUID();
        final UUID readUnreadable = UUID.randomUUID();
        final UUID draftUnavailable = UUID.randomUUID();
        final UUID saveRejected = UUID.randomUUID();
        final UUID attendanceRefused = UUID.randomUUID();
        final UUID shareUncertain = UUID.randomUUID();
        WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + readRejected)).willReturn(failing(400)));
        WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + readUnreadable)).willReturn(okJson("""
                {"hearing": "%s %s %s %s %s"}""".formatted(FORENAME, SURNAME, DATE_OF_BIRTH, URN, ACCOUNT))));
        WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + draftUnavailable))
                .willReturn(okJson(hearingWithPersonalData(draftUnavailable))));
        WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + draftUnavailable + "/" + DAY + "/draft-result"))
                .willReturn(failing(503)));
        commandsAnswer(saveRejected, failing(409));
        commandsAnswer(attendanceRefused, failing(403));
        commandsAnswer(shareUncertain, failing(503));
        pending(readRejected);
        pending(readUnreadable);
        pending(draftUnavailable);
        atRead(saveRejected, "");
        atRead(attendanceRefused, "step = 'DRAFT_SAVED'");
        atRead(shareUncertain, "step = 'ATTENDANCE_SENT', confirmed_defendant_ids = ARRAY[CAST('" + D1
                + "' AS uuid), CAST('" + D2 + "' AS uuid)], command_correlation_id = '"
                + attendanceId(shareUncertain, D2) + "'");

        final List<String> logs = logged(() -> polls(8));

        assertThat(row(readRejected)).containsEntry(STATUS, "TECHNICAL_FAILURE")
                .containsEntry(FAILURE_CODE, "REQUEST_REJECTED");
        assertThat(row(readUnreadable)).containsEntry(STATUS, "TECHNICAL_FAILURE")
                .containsEntry(FAILURE_CODE, "UNREADABLE_RESPONSE");
        assertThat(row(draftUnavailable)).as("backing off at the read").containsEntry(STATUS, IN_PROGRESS)
                .containsEntry(STEP, null);
        assertThat(row(saveRejected)).containsEntry(STATUS, "TECHNICAL_FAILURE")
                .containsEntry(FAILURE_CODE, "REQUEST_REJECTED");
        assertThat(row(attendanceRefused)).containsEntry(STATUS, "NOT_ELIGIBLE")
                .containsEntry(FAILURE_CODE, "NOT_PERMITTED");
        assertThat(row(shareUncertain)).as("uncertain: waits as if accepted").containsEntry(STATUS, IN_PROGRESS)
                .containsEntry(STEP, "SHARE_SENT");
        assertThat(failureDetails()).as("each failure recorded a detail").hasSizeGreaterThanOrEqualTo(4);
        for (final UUID failed : List.of(readRejected, readUnreadable, saveRejected, attendanceRefused)) {
            assertThat(failureDetail(failed)).as("the failure detail of each terminal failure").isNotNull()
                    .matches(DETAIL);
        }
        assertThat(String.join("\n", logs)).as("the failures are logged").contains("failed");
        assertStoredLoggedAndMeasured(logs, List.of(readRejected, readUnreadable, draftUnavailable, saveRejected,
                attendanceRefused, shareUncertain));
    }

    @Test
    @DisplayName("Reference data's failing and unreadable notepad answers carrying personal data: none stored or logged")
    void reference_datas_failures_carrying_personal_data_should_store_and_log_none_of_it() {
        final UUID unavailable = UUID.randomUUID();
        notepad(failing(500));
        atRead(unavailable, "");

        final List<String> failedLogs = logged(() -> polls(1));

        assertThat(row(unavailable)).as("backing off at the save, nothing sent").containsEntry(STATUS, IN_PROGRESS)
                .containsEntry(STEP, "READ");
        assertThat(commandsSent()).isEmpty();
        assertStoredLoggedAndMeasured(failedLogs, List.of(unavailable));

        final UUID unreadable = UUID.randomUUID();
        notepad(okJson("""
                {"originalText": "%s", "resultDefinitionId": "%s", "promptChoices": "%s %s"}"""
                .formatted(BODY_MARKER, URN, FORENAME, ACCOUNT)));
        ticker.advance(Duration.ofHours(1));
        atRead(unreadable, "");

        final List<String> unreadableLogs = logged(() -> polls(1));

        assertThat(row(unreadable)).containsEntry(STATUS, "TECHNICAL_FAILURE")
                .containsEntry(FAILURE_CODE, "UNREADABLE_RESPONSE");
        assertThat(commandsSent()).isEmpty();
        assertStoredLoggedAndMeasured(unreadableLogs, List.of(unavailable, unreadable));
    }

    /** A guard that the scans read what they should: an identifier is found where it is stored. */
    @Test
    @DisplayName("The scans find the markers where 003 stores them, and an id in the rows")
    void the_scans_should_find_a_marker_where_it_is_stored() {
        final UUID hearing = UUID.randomUUID();
        atRead(hearing, "");
        assertThat(String.join("\n", tableText("bulk_resulting"))).contains(CLERK_FORENAME, PROMPT_VALUE);
        assertThat(String.join("\n", tableText("bulk_resulting_hearing"))).contains(hearing.toString());
        assertThat(String.join("\n", batchOutsideWhat003Stores())).contains(BULK.toString())
                .doesNotContain(CLERK_FORENAME, PROMPT_VALUE);
    }

    /**
     * A guard that the log, metric and span scans could fail: a marker put in each place they read
     * (a message, an argument, the MDC, a key-value pair, a cause's cause, a metric tag, a span's name
     * and attributes) is found there.
     */
    @Test
    @DisplayName("The log, metric tag and span scans find a marker in each place they read")
    void the_log_metric_and_span_scans_should_find_a_marker_in_each_place_they_read() {
        final org.slf4j.Logger service = LoggerFactory.getLogger("uk.gov.hmcts.cp.bulkresulting.guard");
        final List<String> logs = logged(() -> {
            MDC.put("guard", SURNAME);
            try {
                service.atTrace().addKeyValue("guard", URN)
                        .setCause(new IllegalStateException("outer", new IllegalArgumentException(ACCOUNT)))
                        .log("Guard line {} with {}", FORENAME, DATE_OF_BIRTH);
            } finally {
                MDC.remove("guard");
            }
        });
        final String all = String.join("\n", logs);
        assertThat(all).as("message").contains("Guard line " + FORENAME);
        assertThat(all).as("argument").contains(DATE_OF_BIRTH);
        assertThat(all).as("MDC").contains(SURNAME);
        assertThat(all).as("key-value pair").contains(URN);
        assertThat(all).as("the cause's cause").contains(ACCOUNT);

        final Counter counter = Counter.builder("privacy.guard").tag("guard", ORGANISATION).register(meters);
        try {
            assertThat(metricTags()).as("metric tag").contains(ORGANISATION);
        } finally {
            meters.remove(counter);
        }

        // High-cardinality key values reach the span only, not the observation's meters; the meters the
        // observations make are removed so the other cases' tag scans see none of the guard's markers.
        try {
            Observation.createNotStarted(ADDRESS, observations).highCardinalityKeyValue("guard", OFFENCE_TITLE)
                    .start().stop();
            Observation.createNotStarted("privacy.guard", observations)
                    .highCardinalityKeyValue("guard", BODY_MARKER).start().stop();
        } finally {
            meters.getMeters().stream().filter(meter -> meter.getId().getName().startsWith(ADDRESS)
                    || meter.getId().getName().startsWith("privacy.guard")).toList().forEach(meters::remove);
        }
        final String spanText = String.join("\n", spans.lines());
        assertThat(spanText).as("span name").contains(ADDRESS);
        assertThat(spanText).as("span attributes").contains(OFFENCE_TITLE, BODY_MARKER);
        assertThat(metricTags()).as("the guard's meters are removed").doesNotContain(ORGANISATION, BODY_MARKER);
    }
}

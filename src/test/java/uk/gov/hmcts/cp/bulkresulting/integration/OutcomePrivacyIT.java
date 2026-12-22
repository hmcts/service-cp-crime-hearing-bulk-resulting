package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D1;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D2;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.TextMessage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.events.jms.HearingOutcomeListener;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 005 SC-007 and FR-008, FR-019, FR-025: hearing's six events delivered through the subscription in the
 * shapes hearing sends them, carrying users' names and ids, {@code error.reason} text, validator
 * messages, offence titles and a long or free-text {@code rulesEvaluated}, and the STATE "207" read
 * answering with a sharer's name or a refusal body. No stored column, failure detail, log line (at any
 * level of the service's loggers, MDC and arguments included) or metric tag holds any of them; the
 * defendant id is stored only in the kept event's {@code correlation_id}, {@code defendant_id} and, for
 * an attendance only, {@code payload_defendant_id}; another sharer's id (SHARED_ELSEWHERE) or the batch's
 * submitter (every SUCCESS, the STATE "207" read's included, never the line's sharer) only in the row's
 * {@code shared_by}, never logged. Every
 * fixture is synthetic: the names below are invented markers, not people.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.events.enabled=true", "spring.artemis.mode=embedded",
    "bulkresulting.events.sweep-interval=1h", "bulkresulting.pipeline.poll-interval=1h",
    "bulkresulting.pipeline.read-timeout=2s", "bulkresulting.pipeline.send-window=4s"})
class OutcomePrivacyIT {

    private static final String SAVED = "public.hearing.draft-result-saved";
    private static final String ATTENDANCE = "public.hearing.defendant-attendance-updated";
    private static final String SUCCESS = "public.events.hearing.hearing-resulted-success";
    private static final String MANAGE = "public.hearing.manage-results-failed";
    private static final String SHARE_FAILED = "public.hearing.share-results-failed";
    private static final String VALIDATION = "public.hearing.results-validation-failed";
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final String STATUS = "status";
    private static final String FAILURE_CODE = "failure_code";
    private static final Duration PATIENCE = Duration.ofSeconds(15);
    private static final Duration QUIET = Duration.ofMillis(250);
    private static final UUID OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000001");

    /** Users' names, as hearing's payloads and the shared-results read carry them: invented markers. */
    private static final String FORENAME = "Synthetic-Forename-Qxv";
    private static final String SURNAME = "Synthetic-Surname-Qxv";
    private static final String UPDATER = "Synthetic-Updater-Name-Qxv";
    private static final String SHARER_NAME = "Synthetic-Sharer-Name-Qxv";
    private static final String DEFENDANT_NAME = "Synthetic-Defendant-Name-Qxv";
    private static final String REASON = "SYNTHETIC-ERROR-REASON-TEXT";
    private static final String VALIDATOR_MESSAGE = "SYNTHETIC-VALIDATOR-MESSAGE";
    private static final String WARNING_MESSAGE = "SYNTHETIC-VALIDATOR-WARNING";
    private static final String OFFENCE_TITLE = "SYNTHETIC-OFFENCE-TITLE";
    private static final String RULE_TEXT = "SYNTHETIC RULE FREE TEXT";
    private static final String CODE_TEXT = "SYNTHETIC CODE TEXT";
    private static final String BODY_MARKER = "SYNTHETIC-BODY-MARKER";
    private static final String URN = "SYNTHURN0001";
    /** Users' ids: the event's context user, the amending user, the validating user, the sharer. */
    private static final UUID CONTEXT_USER = UUID.fromString("12121212-1212-4121-8121-121212121212");
    private static final UUID AMENDED_BY = UUID.fromString("13131313-1313-4131-8131-131313131313");
    private static final UUID VALIDATED_BY = UUID.fromString("14141414-1414-4141-8141-141414141414");
    private static final UUID SHARER = UUID.fromString("15151515-1515-4151-8151-151515151515");
    private static final List<String> TEXT = List.of(FORENAME, SURNAME, UPDATER, SHARER_NAME, DEFENDANT_NAME,
            REASON, VALIDATOR_MESSAGE, WARNING_MESSAGE, OFFENCE_TITLE, RULE_TEXT, CODE_TEXT, BODY_MARKER, URN);
    private static final List<String> USER_IDS = List.of(CONTEXT_USER.toString(), AMENDED_BY.toString(),
            VALIDATED_BY.toString(), SHARER.toString());
    /** {@code failure_detail}: {@code key=value} pairs from the fixed set only (data-model). */
    private static final Pattern DETAIL = Pattern.compile(
            "(step|attempt|event|type|code|dependency|status|kind)=[A-Za-z0-9_.-]+(;(step|attempt|event|type|code"
                    + "|dependency|status|kind)=[A-Za-z0-9_.-]+)*");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions());

    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private ConnectionFactory connectionFactory;
    @Autowired
    private MeterRegistry meters;

    private final List<String> correlationIds = new ArrayList<>();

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
        PipelineRows.clear(jdbc);
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
        PipelineRows.batch(jdbc, "NOT_PRESENT");
        correlationIds.clear();
    }

    // ---------------------------------------------------------------- fixtures

    /** Hearing's envelope: the context user and the payload as hearing sends it, the names included. */
    private void publish(final String name, final String correlation, final String payload) {
        correlationIds.add(correlation);
        final JmsTemplate jms = new JmsTemplate(connectionFactory);
        jms.setPubSubDomain(true);
        jms.send(HearingOutcomeListener.DESTINATION, session -> {
            final TextMessage message = session.createTextMessage("""
                    {"_metadata": {"id": "%s", "name": "%s", "correlation": {"client": "%s"},
                                   "createdAt": "2026-12-01T10:00:00.000Z",
                                   "context": {"user": "%s"}}, %s}"""
                    .formatted(UUID.randomUUID(), name, correlation, CONTEXT_USER, payload));
            message.setStringProperty("CPPNAME", name);
            return message;
        });
    }

    private static String saveId(final UUID hearing) {
        return PipelineRows.saveId(hearing);
    }

    private static String shareId(final UUID hearing) {
        return PipelineRows.shareId(hearing);
    }

    private void waitingOnSave(final UUID hearing) {
        PipelineRows.row(jdbc, hearing, IN_PROGRESS, "DRAFT_SENT", "command_correlation_id = '" + saveId(hearing)
                + "', next_attempt_at = now() + interval '1 minute'");
    }

    private void waitingOnAttendance(final UUID hearing) {
        PipelineRows.row(jdbc, hearing, IN_PROGRESS, "ATTENDANCE_SENT", "pending_defendant_id = '" + D1
                + "', command_correlation_id = '" + PipelineRows.attendanceId(hearing, D1)
                + "', next_attempt_at = now() + interval '1 minute'");
    }

    private void waitingOnShare(final UUID hearing) {
        PipelineRows.row(jdbc, hearing, IN_PROGRESS, "SHARE_SENT", "command_correlation_id = '" + shareId(hearing)
                + "', share_correlation_ids = ARRAY['" + shareId(hearing) + "'], confirmed_defendant_ids = '{"
                + D1 + "," + D2 + "}', version_read = 3, next_attempt_at = now() + interval '1 minute'");
    }

    /** The user names and version facts hearing sends as {@code info} on a manage-results-failed. */
    private static String manageFailed(final UUID hearing, final String type, final String code) {
        return """
                "hearingId": "%s", "hearingState": "SHARED",
                "error": {"type": "%s", "code": "%s", "reason": "%s"},
                "info": {"hearingDay": "2026-12-01", "version": 4, "lastUpdatedVersion": 4,
                         "userName": "%s %s", "lastUpdatedByUserName": "%s"}"""
                .formatted(hearing, type, code, REASON, FORENAME, SURNAME, UPDATER);
    }

    private static String validationFailed(final UUID hearing, final String rules) {
        return """
                "hearingId": "%s", "hearingDay": "2026-12-01", "userId": "%s",
                "errors": [{"ruleId": "R1", "message": "%s", "offenceTitle": "%s", "defendantName": "%s",
                            "defendantId": "%s", "caseUrn": "%s"}],
                "warnings": [{"ruleId": "R2", "message": "%s"}], "rulesEvaluated": %s"""
                .formatted(hearing, VALIDATED_BY, VALIDATOR_MESSAGE, OFFENCE_TITLE, DEFENDANT_NAME, D1, URN,
                        WARNING_MESSAGE, rules);
    }

    // ---------------------------------------------------------------- reads

    private void allFinal(final int expected) {
        await().atMost(PATIENCE).until(() -> jdbc.sql(
                "SELECT count(*) FILTER (WHERE state <> 'RECEIVED') = :n AND count(*) = :n FROM bulk_event_inbox")
                .param("n", expected).query(Boolean.class).single());
    }

    private Map<String, Object> row(final UUID hearing) {
        return jdbc.sql("""
                        SELECT status, step, failure_code, failure_detail, shared_by::text AS shared_by
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    private List<String> tableText(final String table) {
        return jdbc.sql("SELECT row_to_json(t)::text FROM " + table + " t").query(String.class).list();
    }

    /** Each kept event without the three columns that match it to its row (FR-008). */
    private List<String> keptOutsideTheMatchingColumns() {
        return jdbc.sql("""
                        SELECT (to_jsonb(k) - 'correlation_id' - 'defendant_id' - 'payload_defendant_id')::text
                        FROM bulk_event_inbox k""").query(String.class).list();
    }

    private List<String> rowsOutsideSharedBy() {
        return jdbc.sql("SELECT (to_jsonb(h) - 'shared_by')::text FROM bulk_resulting_hearing h")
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
            // A line logged after the last commit (after-commit work, another thread) is still caught:
            // the appender stays attached until two polls apart see no new line.
            final AtomicInteger seen = new AtomicInteger(-1);
            await().atMost(PATIENCE).pollInterval(QUIET).until(() -> {
                final int now = lines(appender);
                return seen.getAndSet(now) == now;
            });
            synchronized (appender) {
                return appender.list.stream().map(OutcomePrivacyIT::everything).toList();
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

    private void assertNothingIdentifying(final List<String> lines, final String what) {
        final String all = String.join("\n", lines);
        assertThat(all).as(what + ": names, reasons, messages, titles and free text")
                .doesNotContain(TEXT.toArray(String[]::new));
        assertThat(all).as(what + ": users' ids").doesNotContain(USER_IDS.toArray(String[]::new));
    }

    private void assertStoredAndLogged(final List<String> logs) {
        for (final String table : List.of("bulk_event_inbox", "bulk_resulting_hearing", "bulk_draft_owner",
                "bulk_resulting", "bulk_inflight")) {
            final List<String> stored = "bulk_resulting_hearing".equals(table) ? rowsOutsideSharedBy()
                    : tableText(table);
            assertNothingIdentifying(stored, table);
        }
        assertThat(String.join("\n", keptOutsideTheMatchingColumns()))
                .as("the defendant id only in the kept event's three matching columns")
                .doesNotContain(D1.toString(), D2.toString());
        assertThat(failureDetails()).as("failure details: fixed keys only, no defendant id").isNotEmpty()
                .allSatisfy(detail -> assertThat(detail).matches(DETAIL)
                        .doesNotContain(D1.toString(), D2.toString()));
        assertNothingIdentifying(logs, "log lines");
        assertThat(String.join("\n", logs)).as("log lines: no defendant id and no correlation id as received")
                .doesNotContain(D1.toString(), D2.toString())
                .doesNotContain(correlationIds.toArray(String[]::new));
        assertNothingIdentifying(metricTags(), "metric tags");
        assertThat(String.join("\n", metricTags())).as("metric tags: no defendant id")
                .doesNotContain(D1.toString(), D2.toString());
        assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(".*")))).as("no hearing command (FR-026)")
                .isEmpty();
    }

    // ---------------------------------------------------------------- the six events

    @Test
    @DisplayName("The six events carrying names, ids, reasons, messages and titles store and log none of them")
    void the_six_events_with_names_ids_reasons_messages_and_titles_should_store_and_log_none_of_them() {
        final UUID saved = UUID.randomUUID();
        final UUID saveRejected = UUID.randomUUID();
        final UUID attended = UUID.randomUUID();
        final UUID mismatched = UUID.randomUUID();
        final UUID shared = UUID.randomUUID();
        final UUID conflict = UUID.randomUUID();
        final UUID locked = UUID.randomUUID();
        final UUID shareFailed = UUID.randomUUID();
        final UUID freeTextRules = UUID.randomUUID();
        final UUID longRules = UUID.randomUUID();
        waitingOnSave(saved);
        waitingOnSave(saveRejected);
        waitingOnAttendance(attended);
        waitingOnAttendance(mismatched);
        List.of(shared, conflict, locked, shareFailed, freeTextRules, longRules).forEach(this::waitingOnShare);
        final String manyRules = IntStream.range(0, 51).mapToObj(n -> "\"R" + n + "\"")
                .collect(Collectors.joining(", ", "[", "]"));

        final List<String> logs = logged(() -> {
            // The older save raises it with defendantId, offenceId and targetId as well.
            publish(SAVED, saveId(saved), """
                    "hearingId": "%s", "defendantId": "%s", "offenceId": "%s", "targetId": "%s\""""
                    .formatted(saved, D1, OFFENCE, UUID.randomUUID()));
            publish(MANAGE, saveId(saveRejected), manageFailed(saveRejected, "STATE", CODE_TEXT));
            publish(ATTENDANCE, PipelineRows.attendanceId(attended, D1), """
                    "hearingId": "%s", "defendantId": "%s", "defendantName": "%s",
                    "attendanceDay": {"day": "2026-12-01", "attendanceType": "IN_PERSON"}"""
                    .formatted(attended, D1, DEFENDANT_NAME));
            publish(ATTENDANCE, PipelineRows.attendanceId(mismatched, D1), """
                    "hearingId": "%s", "defendantId": "%s", "defendantName": "%s",
                    "attendanceDay": {"day": "2026-12-01", "attendanceType": "IN_PERSON"}"""
                    .formatted(mismatched, D2, DEFENDANT_NAME));
            publish(SUCCESS, shareId(shared), """
                    "hearingId": "%s", "sharedBy": {"userId": "%s", "firstName": "%s", "lastName": "%s"}"""
                    .formatted(shared, CONTEXT_USER, FORENAME, SURNAME));
            publish(MANAGE, shareId(conflict), manageFailed(conflict, "VERSION", "102"));
            publish(MANAGE, shareId(locked), manageFailed(locked, "STATE", "206"));
            publish(SHARE_FAILED, shareId(shareFailed), """
                    "hearingId": "%s", "amendedByUserId": "%s", "hearingState": "SHARED", "reason": "%s\""""
                    .formatted(shareFailed, AMENDED_BY, REASON));
            publish(VALIDATION, shareId(freeTextRules), validationFailed(freeTextRules,
                    "[\"R1\", \"" + RULE_TEXT + "\"]"));
            publish(VALIDATION, shareId(longRules), validationFailed(longRules, manyRules));
            allFinal(10);
        });

        assertThat(row(saved)).containsEntry(STATUS, IN_PROGRESS).containsEntry("step", "DRAFT_SAVED");
        assertThat(row(saveRejected)).containsEntry(STATUS, "TECHNICAL_FAILURE")
                .containsEntry(FAILURE_CODE, "UNRECOGNISED_HEARING_ERROR");
        assertThat(row(attended)).containsEntry(STATUS, IN_PROGRESS);
        assertThat(row(shared)).containsEntry(STATUS, "SUCCESS")
                .containsEntry("shared_by", PipelineRows.USER.toString());
        assertThat(String.join("\n", logs)).as("the submitter's id, now in shared_by, is never logged")
                .doesNotContain(PipelineRows.USER.toString());
        assertThat(row(conflict)).containsEntry(STATUS, "UNCONFIRMED").containsEntry(FAILURE_CODE, "CONFLICT_PENDING");
        assertThat(row(locked)).containsEntry(STATUS, "NOT_ELIGIBLE").containsEntry(FAILURE_CODE, "HEARING_LOCKED");
        assertThat(row(shareFailed)).containsEntry(STATUS, "NOT_ELIGIBLE");
        assertThat(row(freeTextRules)).containsEntry(STATUS, "VALIDATION_FAILED");
        assertThat(row(longRules)).containsEntry(STATUS, "VALIDATION_FAILED");
        assertThat(jdbc.sql("SELECT state || ':' || reason FROM bulk_event_inbox WHERE hearing_id = :h")
                .param("h", mismatched).query(String.class).single()).isEqualTo("ERROR:PAYLOAD_MISMATCH");
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM bulk_event_inbox
                        WHERE event_name = :n AND rules_evaluated IS NOT NULL""")
                .param("n", VALIDATION).query(Integer.class).single())
                .as("a free-text or long rulesEvaluated is not stored").isZero();
        assertThat(jdbc.sql("SELECT error_type || ':' || coalesce(error_code, 'none') FROM bulk_event_inbox "
                + "WHERE hearing_id = :h").param("h", saveRejected).query(String.class).single())
                .as("a free-text code is judged and not stored").isEqualTo("STATE:none");
        assertThat(jdbc.sql("SELECT payload_defendant_id IS NULL FROM bulk_event_inbox WHERE hearing_id = :h")
                .param("h", saved).query(Boolean.class).single()).as("a draft-saved's defendant is not read").isTrue();
        assertThat(jdbc.sql("SELECT payload_defendant_id::text FROM bulk_event_inbox WHERE hearing_id = :h")
                .param("h", attended).query(String.class).single()).isEqualTo(D1.toString());
        assertStoredAndLogged(logs);
    }

    // ---------------------------------------------------------------- the STATE "207" read

    @Test
    @DisplayName("The STATE 207 read's sharers and refusal body: only the sharers' ids stored, none logged")
    void the_207_reads_sharer_and_refusal_body_should_store_only_the_sharers_id_and_log_neither() {
        final UUID elsewhere = UUID.randomUUID();
        final UUID refused = UUID.randomUUID();
        final UUID own = UUID.randomUUID();
        waitingOnShare(elsewhere);
        waitingOnShare(refused);
        waitingOnShare(own);
        WIREMOCK.stubFor(get(urlPathEqualTo(sharedResults(own))).willReturn(okJson("""
                {"resultLines": [{"resultLineId": "%s", "offenceId": "%s", "sharedDate": "2026-12-01",
                                  "delegatedPowers": {"userId": "%s", "firstName": "%s", "lastName": "%s"}}]}"""
                .formatted(ResultLineIds.lineId(BULK, own, OFFENCE, 0), OFFENCE, SHARER, SHARER_NAME, SURNAME))));
        WIREMOCK.stubFor(get(urlPathEqualTo(sharedResults(elsewhere))).willReturn(okJson("""
                {"resultLines": [{"resultLineId": "%s", "offenceId": "%s", "sharedDate": "2026-12-01",
                                  "resultText": "%s", "offenceTitle": "%s",
                                  "delegatedPowers": {"userId": "%s", "firstName": "%s", "lastName": "%s"}}]}"""
                .formatted(ResultLineIds.lineId(UUID.randomUUID(), elsewhere, OFFENCE, 0), OFFENCE, REASON,
                        OFFENCE_TITLE, SHARER, SHARER_NAME, SURNAME))));
        WIREMOCK.stubFor(get(urlPathEqualTo(sharedResults(refused))).willReturn(aResponse().withStatus(400)
                .withBody(BODY_MARKER + " " + SHARER + " " + FORENAME)));

        final List<String> logs = logged(() -> {
            publish(MANAGE, shareId(elsewhere), manageFailed(elsewhere, "STATE", "207"));
            publish(MANAGE, shareId(refused), manageFailed(refused, "STATE", "207"));
            publish(MANAGE, shareId(own), manageFailed(own, "STATE", "207"));
            allFinal(3);
        });

        assertThat(row(elsewhere)).containsEntry(STATUS, "SHARED_ELSEWHERE")
                .containsEntry("shared_by", SHARER.toString());
        assertThat(row(own)).as("this batch's line: SUCCESS with the submitter stored, not the line's sharer")
                .containsEntry(STATUS, "SUCCESS").containsEntry("shared_by", PipelineRows.USER.toString());
        assertThat(String.join("\n", logs)).as("the submitter's id, now in shared_by, is never logged")
                .doesNotContain(PipelineRows.USER.toString());
        assertThat(String.join("\n", metricTags())).as("the submitter's id is never a metric tag")
                .doesNotContain(PipelineRows.USER.toString());
        assertThat(row(refused)).containsEntry(STATUS, "TECHNICAL_FAILURE")
                .containsEntry(FAILURE_CODE, "REQUEST_REJECTED");
        assertThat(String.join("\n", logs)).as("the failed read is logged").contains("query failed");
        assertStoredAndLogged(logs);
    }

    private static String sharedResults(final UUID hearing) {
        return "/hearing-query-api/query/api/rest/hearing/hearings/" + hearing + "/" + PipelineRows.DAY
                + "/share-results";
    }

    /** The batch's id stays in the rows it names: a guard that the scan reads the rows it should. */
    @Test
    @DisplayName("The scan finds an identifier where it is stored")
    void the_scan_should_find_an_identifier_where_it_is_stored() {
        final UUID hearing = UUID.randomUUID();
        waitingOnSave(hearing);
        assertThat(String.join("\n", rowsOutsideSharedBy())).contains(BULK.toString(), hearing.toString());
        assertThat(String.join("\n", tableText("bulk_resulting"))).contains(BULK.toString());
    }
}

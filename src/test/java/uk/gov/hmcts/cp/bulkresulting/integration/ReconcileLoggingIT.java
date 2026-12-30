package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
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
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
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
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLock;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunOutcome;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * 006 User Story 6, scenario 6 (FR-021, FR-027; SC-006; constitution Principle VII): every run ends with exactly
 * one {@code job run finished} line, INFO, or WARN when the run failed, with the job, its run id, its start and end,
 * how it ended and every count; and the five other lines of plan.md, Logging, are written with their fields. No
 * line, at any level of the service's loggers (TRACE included; message, arguments, MDC and throwable chain), holds
 * the submitter's or a sharer's id, a response body, a name or a marker from the stubs; no metric tag or span
 * attribute holds a bulkId or a {@code batchRef}; a batch with a {@code batch_ref} is logged by it, never by its
 * bulkId. The service's own context; reconcile is the context's runner, called directly under a lease from the
 * context's lock. Every fixture is synthetic: the names and markers below are invented, not people.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.pipeline.dispatch=off", "bulkresulting.pipeline.poll-interval=1h"})
@Import(CapturedSpans.Configuration.class)
@DisplayName("Reconcile's run line and its other lines, with no personal data (US6 sc 6; FR-021, FR-027; SC-006)")
class ReconcileLoggingIT {

    private static final String SHARE_RESULTS = "/hearing-query-api/query/api/rest/hearing/hearings/%s/%s/share-results";
    private static final String DAY = "2026-12-01";
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777f01");
    private static final UUID SHARER = UUID.fromString("15151515-1515-4151-8151-151515151f01");
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111f01");
    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000f01");
    private static final UUID BULK_WITHHELD = UUID.fromString("b0000000-0000-4000-8000-000000000f02");
    private static final UUID BATCH_REF = UUID.fromString("ba000000-0000-4000-8000-000000000f02");
    private static final UUID BULK_BAD_TEMPLATE = UUID.fromString("b0000000-0000-4000-8000-000000000f03");
    private static final UUID DEFENDANT = UUID.fromString("d0000000-0000-4000-8000-000000000f01");
    private static final UUID OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000f01");
    private static final String TARGETS = """
            [{"caseId": "ca000000-0000-4000-8000-000000000f01",
              "defendants": [{"defendantId": "%s", "offenceIds": ["%s"]}]}]""".formatted(DEFENDANT, OFFENCE);
    /** Invented markers: a clerk's and a sharer's name, a defendant's name and a body's free text. */
    private static final String CLERK_NAME = "Synthetic-Clerk-Name-Rkz";
    private static final String SHARER_NAME = "Synthetic-Sharer-Name-Rkz";
    private static final String DEFENDANT_NAME = "Synthetic-Defendant-Name-Rkz";
    private static final String BODY_MARKER = "SYNTHETIC-RECONCILE-BODY-MARKER";
    private static final List<String> MARKERS = List.of(CLERK_NAME, SHARER_NAME, DEFENDANT_NAME, BODY_MARKER,
            SUBMITTER.toString(), SHARER.toString());
    private static final String RUN_LINE = "job run finished";
    private static final String TEMPLATE_LINE =
            "Reconcile row left unchanged: the stored batch template is not a JSON array";
    private static final String JOB = "job";
    private static final String RUN_ID = "runId";
    private static final String RUN_RESULT = "runResult";
    private static final String BULK_ID = "bulkId";
    private static final String HEARING_ID = "hearingId";
    private static final String PARKING_REASON = "parkingReason";
    private static final Duration PATIENCE = Duration.ofSeconds(15);
    private static final Duration QUIET = Duration.ofMillis(250);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions());

    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private ReconcileRunner runner;
    @Autowired
    private RunLock lock;
    @Autowired
    private MeterRegistry meters;
    @Autowired
    private CapturedSpans spans;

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
        // Any share read not stubbed below: the day not shared, the body carrying a name and a marker.
        WIREMOCK.stubFor(get(urlPathMatching(".*/share-results")).atPriority(10).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("{\"resultLines\": [], \"note\": \"" + BODY_MARKER + "\", \"defendantName\": \""
                        + DEFENDANT_NAME + "\"}")));
        spans.clear();
        jdbc.sql("DELETE FROM bulk_job_lock").update();
        jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = NULL").update();
        jdbc.sql("UPDATE bulk_inflight SET hearing_id = NULL, bulk_id = NULL, taken_at = NULL").update();
        jdbc.sql("DELETE FROM bulk_event_inbox").update();
        for (final String table : List.of("bulk_draft_owner", "bulk_resulting_hearing", "bulk_resulting")) {
            jdbc.sql("DELETE FROM " + table).update();
        }
        batch(BULK, null, "[{}]");
        batch(BULK_WITHHELD, BATCH_REF, "[{}]");
        batch(BULK_BAD_TEMPLATE, null, "{}");
    }

    @AfterEach
    void noCommand() {
        assertThat(WIREMOCK.findAll(postRequestedFor(anyUrl()))).as("reconcile sends no command").isEmpty();
    }

    // ---------------------------------------------------------------- seeding

    private void batch(final UUID bulkId, final UUID batchRef, final String template) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode, batch_ref)
                        VALUES (:b, :u, 'hash', :c, CAST(:d AS date), CAST(:d AS date), CAST(:t AS jsonb),
                                'NOT_PRESENT', CAST(:clerk AS jsonb), 'IN_PROGRESS', 1, 'enforce', :ref)""")
                .param("b", bulkId).param("u", SUBMITTER).param("c", COURT).param("d", DAY).param("t", template)
                .param("clerk", "{\"userId\": \"" + SUBMITTER + "\", \"firstName\": \"" + CLERK_NAME + "\"}")
                .param("ref", batchRef).update();
    }

    /** An UNCONFIRMED row at SHARE_SENT, first and last UNCONFIRMED the interval given ago, at row version 3. */
    private UUID unconfirmed(final UUID bulkId, final String age) {
        final UUID hearing = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, first_unconfirmed_at, last_unconfirmed_at,
                                                            updated_at, row_version)
                        VALUES (:b, :h, 'UNCONFIRMED', 'SHARE_SENT', 1, 3, CAST(:t AS jsonb),
                                now() - CAST(:age AS interval), now() - CAST(:age AS interval),
                                now() - interval '40 minutes', 3)""")
                .param("b", bulkId).param("h", hearing).param("t", TARGETS).param("age", age).update();
        return hearing;
    }

    /** An unverified NOT_SHARED give-up, given up the interval given ago and last checked ten minutes ago. */
    private UUID givenUp(final String givenUpAgo) {
        final UUID hearing = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, failure_code, given_up_at, give_up_check,
                                                            give_up_checked_at, updated_at, row_version)
                        VALUES (:b, :h, 'NOT_SHARED', 'SHARE_SENT', 1, 3, CAST(:t AS jsonb), 'OUTCOME_NOT_CONFIRMED',
                                now() - CAST(:ago AS interval), 'UNVERIFIED', now() - interval '10 minutes',
                                now() - interval '10 minutes', 5)""")
                .param("b", BULK).param("h", hearing).param("t", TARGETS).param("ago", givenUpAgo).update();
        return hearing;
    }

    /** A slot held by a final row: an orphan. */
    private void orphan() {
        final UUID hearing = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, updated_at,
                                                            row_version)
                        VALUES (:b, :h, 'SUCCESS', 'SHARE_SENT', 1, now() - interval '10 minutes', 5)""")
                .param("b", BULK).param("h", hearing).update();
        jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = 7")
                .param("b", BULK).param("h", hearing).update();
    }

    private static void share(final UUID hearing, final int status, final String body) {
        WIREMOCK.stubFor(get(urlPathEqualTo(SHARE_RESULTS.formatted(hearing, DAY))).atPriority(1)
                .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json")
                        .withBody(body)));
    }

    /** This batch's line for the offence, shared on the day, naming a sharer and the sharer's name. */
    private static String sharedByThisBatch(final UUID hearing) {
        return """
                {"resultLines": [{"resultLineId": "%s", "offenceId": "%s", "sharedDate": "%s",
                  "delegatedPowers": {"userId": "%s", "firstName": "%s"}}], "note": "%s"}"""
                .formatted(ResultLineIds.lineId(BULK, hearing, OFFENCE, 0), OFFENCE, DAY, SHARER, SHARER_NAME,
                        BODY_MARKER);
    }

    // ---------------------------------------------------------------- running and capturing

    /** A run's capture: the lease it ran under, how it ended and every event the service logged meanwhile. */
    private record Captured(RunLease lease, RunOutcome outcome, List<ILoggingEvent> events) {

        private List<ILoggingEvent> named(final String message) {
            return events.stream().filter(event -> event.getFormattedMessage().startsWith(message)).toList();
        }

        private ILoggingEvent only(final String message) {
            final List<ILoggingEvent> found = named(message);
            assertThat(found).as("expected one '" + message + "' line, got " + found.size()).hasSize(1);
            return found.getFirst();
        }
    }

    /** One run under a fresh lease, the lease prepared as given first, the service's loggers at TRACE. */
    private Captured run(final Consumer<RunLease> prepare) {
        final RunLease lease = lock.acquire().orElseThrow();
        try {
            prepare.accept(lease);
            final AtomicReference<RunOutcome> outcome = new AtomicReference<>();
            final List<ILoggingEvent> events = logged(() -> {
                outcome.set(runner.run(lease));
                return outcome.get();
            });
            assertThat(MDC.get(JOB)).as("the run's MDC cleared once it ends").isNull();
            assertThat(MDC.get(RUN_ID)).as("the run's MDC cleared once it ends").isNull();
            return new Captured(lease, outcome.get(), events);
        } finally {
            lock.release(lease);
            jdbc.sql("DELETE FROM bulk_job_lock").update();
        }
    }

    /**
     * Runs the block with the service's loggers at TRACE and returns each event logged meanwhile, on any thread,
     * its MDC fixed on the logging thread; waits until two polls apart see no new event.
     */
    private static List<ILoggingEvent> logged(final Supplier<?> block) {
        final ListAppender<ILoggingEvent> appender = new CapturedLogs.MdcFixingAppender();
        final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        final Logger service = (Logger) LoggerFactory.getLogger("uk.gov.hmcts.cp.bulkresulting");
        final Level level = service.getLevel();
        appender.start();
        root.addAppender(appender);
        service.setLevel(Level.TRACE);
        try {
            block.get();
            final AtomicInteger seen = new AtomicInteger(-1);
            await().atMost(PATIENCE).pollInterval(QUIET).until(() -> {
                final int now = size(appender);
                return seen.getAndSet(now) == now;
            });
            synchronized (appender) {
                return List.copyOf(appender.list);
            }
        } finally {
            service.setLevel(level);
            root.detachAppender(appender);
        }
    }

    private static int size(final ListAppender<ILoggingEvent> appender) {
        synchronized (appender) {
            return appender.list.size();
        }
    }

    /** Everything an event carries: message, MDC, arguments, key-value pairs and the throwable chain. */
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

    private List<String> metricTags() {
        return meters.getMeters().stream().flatMap(meter -> meter.getId().getTags().stream()).map(Tag::getValue)
                .toList();
    }

    /** The run line's fields, each as it is put in the MDC. */
    private static void assertRunLine(final ILoggingEvent line, final RunLease lease, final String result,
                                      final Map<String, String> counts) {
        final Map<String, String> fields = line.getMDCPropertyMap();
        assertThat(fields).containsEntry(JOB, "reconcile").containsEntry(RUN_ID, lease.runId().toString())
                .containsEntry(RUN_RESULT, result).containsEntry("start", lease.lockedAt().toString());
        assertThat(Instant.parse(fields.get("end"))).as("the end, on the database clock plus the run's elapsed time")
                .isAfterOrEqualTo(lease.lockedAt());
        assertThat(fields).containsAllEntriesOf(counts);
        assertThat(fields).as("every count").containsKeys("settled", "resumed", "savesResent", "givenUpVerified",
                "givenUpUnverified", "checksMade", "verified", "corrected", "expired", "carriedForward", "slotsFreed",
                "readsFailed", "readsRefused");
    }

    // ---------------------------------------------------------------- cases

    @Test
    @DisplayName("A completed run: one INFO run line with its fields and counts; the five other lines with theirs; "
            + "nothing identifying in any line, metric tag or span; the batchRef, never the withheld bulkId")
    void a_completed_run_should_write_one_run_line_and_the_other_lines_with_no_personal_data() {
        final UUID gaveUp = unconfirmed(BULK_WITHHELD, "31 minutes");
        final UUID corrected = givenUp("1 hour");
        share(corrected, 200, sharedByThisBatch(corrected));
        final UUID expired = givenUp("25 hours");
        final UUID readFailed = unconfirmed(BULK, "5 minutes");
        share(readFailed, 500, "{\"error\": \"" + BODY_MARKER + "\", \"user\": \"" + SUBMITTER + "\"}");
        final UUID badTemplate = unconfirmed(BULK_BAD_TEMPLATE, "5 minutes");
        final UUID settled = unconfirmed(BULK, "5 minutes");
        share(settled, 200, sharedByThisBatch(settled));
        orphan();

        final Captured run = run(lease -> {});

        assertThat(run.outcome()).isEqualTo(RunOutcome.COMPLETED);
        final ILoggingEvent runLine = run.only(RUN_LINE);
        assertThat(runLine.getLevel()).isEqualTo(Level.INFO);
        assertRunLine(runLine, run.lease(), "completed", Map.ofEntries(Map.entry("givenUpVerified", "1"),
                Map.entry("givenUpUnverified", "0"), Map.entry("corrected", "1"), Map.entry("verified", "0"),
                Map.entry("checksMade", "1"), Map.entry("expired", "1"), Map.entry("readsFailed", "1"),
                Map.entry("slotsFreed", "1"), Map.entry("carriedForward", "1"), Map.entry("readsRefused", "0"),
                Map.entry("resumed", "0"), Map.entry("savesResent", "0"), Map.entry("settled", "{SUCCESS=1}")));
        assertThat(runLine.getMDCPropertyMap()).as("no cause on a run that did not fail").doesNotContainKey("sqlState");

        final ILoggingEvent givenUpLine = run.only("hearing given up");
        assertThat(givenUpLine.getLevel()).isEqualTo(Level.WARN);
        assertThat(givenUpLine.getMDCPropertyMap()).containsEntry("batchRef", BATCH_REF.toString())
                .containsEntry(HEARING_ID, gaveUp.toString()).containsEntry("step", "share")
                .containsEntry("attempt", "1").containsEntry("toStatus", "NOT_SHARED")
                .containsEntry("failureCode", "OUTCOME_NOT_CONFIRMED").containsEntry("giveUpVerified", "true")
                .doesNotContainKey(BULK_ID).as("not parked: no parking reason").doesNotContainKey(PARKING_REASON);
        final ILoggingEvent correctedLine = run.only("give-up corrected");
        assertThat(correctedLine.getLevel()).isEqualTo(Level.INFO);
        assertThat(correctedLine.getMDCPropertyMap()).containsEntry(BULK_ID, BULK.toString())
                .containsEntry(HEARING_ID, corrected.toString()).containsEntry("fromStatus", "NOT_SHARED")
                .containsEntry("toStatus", "SUCCESS");
        final ILoggingEvent expiredLine = run.only("give-up unverified at period end");
        assertThat(expiredLine.getLevel()).isEqualTo(Level.WARN);
        assertThat(expiredLine.getMDCPropertyMap()).containsEntry(BULK_ID, BULK.toString())
                .containsEntry(HEARING_ID, expired.toString()).containsEntry("step", "share")
                .as("not parked: no parking reason").doesNotContainKey(PARKING_REASON);
        final ILoggingEvent readLine = run.only("hearing read failed");
        assertThat(readLine.getLevel()).isEqualTo(Level.WARN);
        assertThat(readLine.getMDCPropertyMap()).containsEntry(BULK_ID, BULK.toString())
                .containsEntry(HEARING_ID, readFailed.toString())
                .containsEntry("operation", "hearing.get-share-result-v2").containsEntry("failure", "status=500")
                .containsKey("elapsedMs");
        final ILoggingEvent templateLine = run.only(TEMPLATE_LINE);
        assertThat(templateLine.getLevel()).isEqualTo(Level.ERROR);
        assertThat(templateLine.getFormattedMessage()).contains("batch=" + BULK_BAD_TEMPLATE)
                .contains("column=bulk_resulting.template").doesNotContain(badTemplate.toString());

        final String all = String.join("\n", run.events().stream().map(ReconcileLoggingIT::everything).toList());
        assertThat(all).as("no user id, name, body or marker from the stubs").doesNotContain(MARKERS);
        assertThat(all).as("the withheld bulkId never logged").doesNotContain(BULK_WITHHELD.toString());
        final String tagsAndSpans = String.join("\n", metricTags()) + "\n" + String.join("\n", spans.lines());
        assertThat(tagsAndSpans).as("no bulkId or batchRef in a metric tag or span attribute")
                .doesNotContain(BULK.toString(), BULK_WITHHELD.toString(), BATCH_REF.toString(),
                        BULK_BAD_TEMPLATE.toString());
        assertThat(tagsAndSpans).as("no user id or marker in a metric tag or span attribute").doesNotContain(MARKERS);
    }

    @Test
    @DisplayName("A run cut off (its lease taken over before its first change): one INFO run line, runResult cut_off, "
            + "the slot not freed and carried forward")
    void a_cut_off_run_should_write_one_info_run_line() {
        orphan();

        final Captured run = run(lease -> jdbc.sql("UPDATE bulk_job_lock SET locked_by = 'another-pod/synthetic'")
                .update());

        assertThat(run.outcome()).isEqualTo(RunOutcome.CUT_OFF);
        final ILoggingEvent runLine = run.only(RUN_LINE);
        assertThat(runLine.getLevel()).isEqualTo(Level.INFO);
        assertRunLine(runLine, run.lease(), "cut_off", Map.of("slotsFreed", "0", "carriedForward", "1"));
    }

    @Test
    @DisplayName("The run line's fields are in the MDC for that line only: what the MDC held under those names "
            + "before the run is put back once it is written, as the store's and the reader's lines do")
    void the_run_line_should_put_back_what_the_mdc_held() {
        orphan();
        MDC.put(RUN_RESULT, "outer-result");
        MDC.put("slotsFreed", "outer-count");
        final Captured run;
        final String resultAfter;
        final String countAfter;
        try {
            run = run(lease -> {});
            resultAfter = MDC.get(RUN_RESULT);
            countAfter = MDC.get("slotsFreed");
        } finally {
            MDC.remove(RUN_RESULT);
            MDC.remove("slotsFreed");
        }

        assertRunLine(run.only(RUN_LINE), run.lease(), "completed", Map.of("slotsFreed", "1"));
        assertThat(resultAfter).as("what the MDC held put back").isEqualTo("outer-result");
        assertThat(countAfter).as("what the MDC held put back").isEqualTo("outer-count");
    }

    @Test
    @DisplayName("A run failed (its change refused by the database, P0001): one WARN run line, runResult failed")
    void a_failed_run_should_write_one_warn_run_line() {
        orphan();
        jdbc.sql("""
                CREATE FUNCTION refuse_update() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'synthetic refusal' USING ERRCODE = 'P0001';
                END $$""").update();
        jdbc.sql("CREATE TRIGGER refuse_update BEFORE UPDATE ON bulk_inflight FOR EACH ROW EXECUTE FUNCTION "
                + "refuse_update()").update();
        final Captured run;
        try {
            run = run(lease -> {});
        } finally {
            jdbc.sql("DROP TRIGGER refuse_update ON bulk_inflight").update();
            jdbc.sql("DROP FUNCTION refuse_update()").update();
        }

        assertThat(run.outcome()).isEqualTo(RunOutcome.FAILED);
        final ILoggingEvent runLine = run.only(RUN_LINE);
        assertThat(runLine.getLevel()).isEqualTo(Level.WARN);
        assertRunLine(runLine, run.lease(), "failed", Map.of("slotsFreed", "0", "sqlState", "P0001"));
    }
}

package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.github.tomakehurst.wiremock.WireMockServer;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.batch.RunFence;
import uk.gov.hmcts.cp.bulkresulting.config.ReconcileConfiguration;
import uk.gov.hmcts.cp.bulkresulting.cp.ReconcileHearingReader;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.NoOpReconcileObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileDecider;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileSettings;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunOutcome;
import uk.gov.hmcts.cp.bulkresulting.scheduling.JdbcRunLock;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * quickstart.md as a test: every row of its table, and its Resume and Save resend cases, against rows seeded by
 * its {@code seed} (the same statements, its {@code age} and {@code park} bound) and WireMock stubs built as its
 * {@code stub} builds them (the path, the vendor media type and the stored submitter's {@code CJSCPPUID}, priority
 * 1), with its synthetic ids, line ids and share-result bodies. Each run is the real runner under a lease from
 * {@link JdbcRunLock}, driven by the test at the starting values (quickstart.md's short run timings change when a
 * run fires, not what it decides). No Spring context: one schema migrated by Flyway from V1.
 */
@Testcontainers
@DisplayName("quickstart.md, row by row")
class ReconcileQuickstartIT {

    private static final String SCHEMA = "reconcile_quickstart";
    private static final ReconcileSettings SETTINGS = new ReconcileSettings(Duration.ofMinutes(5),
            Duration.ofMinutes(30), Duration.ofSeconds(255), Duration.ofSeconds(30), Duration.ofSeconds(30),
            Duration.ofSeconds(2), Duration.ofSeconds(10), 10, 10, 50, Duration.ofHours(24), Duration.ofSeconds(60));
    private static final UUID BULK = UUID.fromString("66666666-6666-4666-8666-000000000001");
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID HEARING = UUID.fromString("33333333-3333-4333-8333-000000000001");
    private static final UUID OFFENCE_1 = UUID.fromString("99999999-9999-4999-8999-000000000001");
    private static final UUID OFFENCE_2 = UUID.fromString("99999999-9999-4999-8999-000000000002");
    private static final UUID CLERK = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-000000000001");
    private static final String H = "/hearing-query-api/query/api/rest/hearing/hearings/" + HEARING + "/2026-12-01";
    private static final String OURS1 = """
            {"resultLineId": "05927c31-b43d-3e4e-ac5b-5a3b4ed3f9aa", "offenceId": "99999999-9999-4999-8999-000000000001", \
            "sharedDate": "2026-12-01"}""";
    private static final String CLERK1 = """
            {"resultLineId": "aaaaaaaa-aaaa-4aaa-8aaa-000000000001", "offenceId": "99999999-9999-4999-8999-000000000001", \
            "sharedDate": "2026-12-01", "delegatedPowers": {"userId": "bbbbbbbb-bbbb-4bbb-8bbb-000000000001"}}""";
    private static final String CLERK2 = """
            {"resultLineId": "aaaaaaaa-aaaa-4aaa-8aaa-000000000002", "offenceId": "99999999-9999-4999-8999-000000000002", \
            "sharedDate": "2026-12-01", "delegatedPowers": {"userId": "bbbbbbbb-bbbb-4bbb-8bbb-000000000001"}}""";
    /** 1 December 2026 00:00 Europe/London. */
    private static final Instant DAY_START = LocalDate.of(2026, 12, 1).atStartOfDay(ZoneId.of("Europe/London"))
            .toInstant();
    private static final String NO_PARK = "";
    private static final String CONFLICT_PENDING = "CONFLICT_PENDING";
    private static final String ALL_TARGETS_SHARED_PENDING = "ALL_TARGETS_SHARED_PENDING";
    private static final String STATUS = "status";
    private static final String STEP = "step";
    private static final String FAILURE_CODE = "failure_code";
    private static final String GIVE_UP_CHECK = "give_up_check";
    private static final String SHARED_BY = "shared_by";
    private static final String SHARED_AT = "shared_at";
    private static final String ATTEMPT = "attempt";
    private static final String RESUMED = "resumed";
    private static final String UNCONFIRMED = "UNCONFIRMED";
    private static final String NOT_SHARED = "NOT_SHARED";
    private static final String SHARED_ELSEWHERE = "SHARED_ELSEWHERE";
    private static final String NONE = "{\"resultLines\": []}";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());

    private static JdbcClient client;
    private static JdbcRunLock lock;
    private static ReconcileRunner runner;

    @BeforeAll
    static void start() {
        WIREMOCK.start();
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(SCHEMA).locations("classpath:db/migration").load().migrate();
        final String url = POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + SCHEMA;
        final DataSource dataSource = new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
        client = JdbcClient.create(dataSource);
        final DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        final RunFence fence = new RunFence(client, ReconcileConfiguration.fenceTransactions(transactionManager),
                System::nanoTime);
        final JdbcReconcileStore store = new JdbcReconcileStore(client, new TransactionTemplate(transactionManager),
                SETTINGS.giveUpBudget(), SETTINGS.eventWait(), SETTINGS.verificationPeriod(), Duration.ofSeconds(30),
                Duration.ofSeconds(5), fence, new NoOpPipelineObserver(), 10);
        lock = new JdbcRunLock(client, SETTINGS.lockAtMostFor(), SETTINGS.lockAtLeastFor(), SETTINGS.runMargin(),
                "quickstart-it", System::nanoTime);
        runner = new ReconcileRunner(store, new ReconcileHearingReader(Loopback.baseUrl(WIREMOCK),
                SETTINGS.connectTimeout(), SETTINGS.readTimeout(), new NoOpCallObserver()), new ReconcileDecider(),
                new NoOpReconcileObserver(), SETTINGS, System::nanoTime);
    }

    @AfterAll
    static void stop() {
        WIREMOCK.stop();
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
        client.sql("DELETE FROM bulk_job_lock").update();
        client.sql("UPDATE bulk_resulting_hearing SET inflight_slot = NULL").update();
        client.sql("UPDATE bulk_inflight SET hearing_id = NULL, bulk_id = NULL, taken_at = NULL").update();
    }

    // ---------------------------------------------------------------- quickstart.md's seed and stub

    /** quickstart.md's {@code seed}: $1 = age in minutes, $2 = park ('' for none). */
    private static void seed(final int age, final String park) {
        client.sql("UPDATE bulk_inflight SET hearing_id = NULL, bulk_id = NULL, taken_at = NULL").update();
        client.sql("DELETE FROM bulk_draft_owner").update();
        client.sql("DELETE FROM bulk_resulting_hearing").update();
        client.sql("DELETE FROM bulk_resulting").update();
        client.sql("""
                INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                            hearing_date, template, template_validation_mode, status, hearing_count)
                VALUES ('66666666-6666-4666-8666-000000000001', '77777777-7777-4777-8777-777777777777', 'seed',
                        '11111111-1111-4111-8111-111111111111', DATE '2026-12-01', DATE '2026-12-01',
                        '[{"lineId": "88888888-8888-4888-8888-000000000001", "shortCode": "FO"}]', 'enforce',
                        'IN_PROGRESS', 1)""").update();
        client.sql("""
                INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, case_ids, status, step, version_read,
                                                    attempt, failure_code, read_targets,
                                                    first_unconfirmed_at, last_unconfirmed_at)
                VALUES ('66666666-6666-4666-8666-000000000001', '33333333-3333-4333-8333-000000000001',
                        '{44444444-4444-4444-8444-000000000001}', 'UNCONFIRMED', 'SHARE_SENT', 3, 1,
                        NULLIF(:park, ''),
                        '[{"caseId": "44444444-4444-4444-8444-000000000001", "defendants": [{
                           "defendantId": "55555555-5555-4555-8555-000000000001",
                           "masterDefendantId": "55555555-5555-4555-8555-000000000001",
                           "offenceIds": ["99999999-9999-4999-8999-000000000001",
                                          "99999999-9999-4999-8999-000000000002"]}]}]',
                        now() - make_interval(mins => :age), now() - make_interval(mins => :age))""")
                .param("park", park).param("age", age).update();
    }

    /** quickstart.md's {@code stub}: $1 = share-results or draft-result, $2 = media type suffix, $3, $4. */
    private static void stub(final String path, final String type, final int status, final String jsonBody) {
        WIREMOCK.stubFor(get(urlPathEqualTo(H + "/" + path)).atPriority(1)
                .withHeader("Accept", equalTo("application/vnd.hearing." + type + "+json"))
                .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json")
                        .withBody(jsonBody)));
    }

    private static void share(final int status, final String jsonBody) {
        stub("share-results", "get-share-result-v2", status, jsonBody);
    }

    private static String lines(final String... lines) {
        return "{\"resultLines\": [" + String.join(", ", lines) + "]}";
    }

    /** quickstart.md's Resume: the ownership record, as its {@code psql -c} inserts it, and the draft at 4. */
    private static void resumeSetUp() {
        client.sql("""
                INSERT INTO bulk_draft_owner VALUES ('33333333-3333-4333-8333-000000000001', DATE '2026-12-01', 4,
                 '66666666-6666-4666-8666-000000000001')""").update();
        stub("draft-result", "get-draft-result-v2", 200, """
                {"version": 4, "resultLines": {
                  "05927c31-b43d-3e4e-ac5b-5a3b4ed3f9aa": {}, "b994a5fa-d901-3a38-b4aa-5d52854f42f2": {}}}""");
    }

    // ---------------------------------------------------------------- running and reading

    /** One run under a fresh lease, completed, sending no command. */
    private static void run() {
        final RunLease lease = lock.acquire().orElseThrow();
        try {
            assertThat(runner.run(lease)).as("the run completes").isEqualTo(RunOutcome.COMPLETED);
        } finally {
            lock.release(lease);
            client.sql("DELETE FROM bulk_job_lock").update();
        }
        assertThat(WIREMOCK.findAll(postRequestedFor(anyUrl()))).as("no command sent").isEmpty();
    }

    /** quickstart.md's check of the row, with the slot table's own side of its slot. */
    private static Map<String, Object> row() {
        return client.sql("""
                        SELECT h.status, h.step, h.attempt, h.failure_code, h.give_up_check, h.shared_by, h.shared_at,
                               h.resumed_at IS NOT NULL AS resumed, h.version_read, h.read_targets::text AS targets,
                               h.next_attempt_at <= now() AS due, h.pending_defendant_id, h.inflight_slot,
                               s.token_id AS held_slot
                        FROM bulk_resulting_hearing h
                        LEFT JOIN bulk_inflight s ON s.hearing_id = h.hearing_id AND s.bulk_id = h.bulk_id""")
                .query().singleRow();
    }

    /** quickstart.md's check of the batch. */
    private static Map<String, Object> batch() {
        return client.sql("SELECT status, done_count, failed_count FROM bulk_resulting").query().singleRow();
    }

    private static Instant sharedAt() {
        return client.sql("SELECT shared_at FROM bulk_resulting_hearing").query(OffsetDateTime.class).single()
                .toInstant();
    }

    private static void assertUnchanged(final String park) {
        assertThat(row()).as("unchanged").containsEntry(STATUS, UNCONFIRMED).containsEntry(FAILURE_CODE,
                park.isEmpty() ? null : park).containsEntry(ATTEMPT, 1).containsEntry(RESUMED, false)
                .containsEntry(GIVE_UP_CHECK, null);
    }

    // ---------------------------------------------------------------- the table

    @Test
    @DisplayName("This batch's line ids are the ones quickstart.md lists")
    void the_line_ids_should_be_quickstarts() {
        assertThat(ResultLineIds.lineId(BULK, HEARING, OFFENCE_1, 0))
                .isEqualTo(UUID.fromString("05927c31-b43d-3e4e-ac5b-5a3b4ed3f9aa"));
        assertThat(ResultLineIds.lineId(BULK, HEARING, OFFENCE_2, 0))
                .isEqualTo(UUID.fromString("b994a5fa-d901-3a38-b4aa-5d52854f42f2"));
    }

    @Test
    @DisplayName("31 '', [$OURS1, $CLERK2]: SUCCESS, the batch's created_by at 1 December 00:00 Europe/London; "
            + "batch COMPLETED; one run line")
    void every_offence_shared_with_a_line_of_ours_should_settle_success() {
        seed(31, NO_PARK);
        share(200, lines(OURS1, CLERK2));

        final List<ILoggingEvent> events;
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            run();
            events = capture.quietEvents();
        }

        assertThat(row()).containsEntry(STATUS, "SUCCESS").containsEntry(SHARED_BY, SUBMITTER);
        assertThat(sharedAt()).isEqualTo(DAY_START);
        assertThat(batch()).containsEntry(STATUS, "COMPLETED");
        assertThat(events).filteredOn(event -> "job run finished".equals(event.getFormattedMessage()))
                .as("one run line").hasSize(1);
    }

    @Test
    @DisplayName("31 '', [$CLERK1, $CLERK2]: SHARED_ELSEWHERE, the clerk at 1 December 00:00 Europe/London")
    void every_offence_shared_by_a_clerk_should_settle_shared_elsewhere() {
        seed(31, NO_PARK);
        share(200, lines(CLERK1, CLERK2));

        run();

        assertThat(row()).containsEntry(STATUS, SHARED_ELSEWHERE).containsEntry(SHARED_BY, CLERK)
                .containsEntry(FAILURE_CODE, null);
        assertThat(sharedAt()).isEqualTo(DAY_START);
    }

    @Test
    @DisplayName("31 '', []: NOT_SHARED (OUTCOME_NOT_CONFIRMED), VERIFIED; batch FAILED; one give-up warning")
    void nothing_shared_past_the_deadline_should_give_up_verified() {
        seed(31, NO_PARK);
        share(200, NONE);

        final List<ILoggingEvent> events;
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            run();
            events = capture.quietEvents();
        }

        assertThat(row()).containsEntry(STATUS, NOT_SHARED).containsEntry(FAILURE_CODE, "OUTCOME_NOT_CONFIRMED")
                .containsEntry(GIVE_UP_CHECK, "VERIFIED");
        assertThat(batch()).containsEntry(STATUS, "FAILED");
        assertThat(events).filteredOn(event -> "hearing given up".equals(event.getFormattedMessage()))
                .as("one give-up warning with the status and failure code").singleElement()
                .satisfies(event -> {
                    assertThat(event.getLevel()).isEqualTo(Level.WARN);
                    assertThat(event.getMDCPropertyMap()).containsEntry("toStatus", NOT_SHARED)
                            .containsEntry("failureCode", "OUTCOME_NOT_CONFIRMED");
                });
    }

    @Test
    @DisplayName("31 '', [$OURS1]: partly shared, NOT_SHARED UNVERIFIED, checked again on the next run, never "
            + "UNATTRIBUTED")
    void a_partly_shared_day_past_the_deadline_should_give_up_unverified_and_be_checked_again() {
        seed(31, NO_PARK);
        share(200, lines(OURS1));

        run();

        assertThat(row()).containsEntry(STATUS, NOT_SHARED).containsEntry(FAILURE_CODE, "OUTCOME_NOT_CONFIRMED")
                .containsEntry(GIVE_UP_CHECK, "UNVERIFIED");
        WIREMOCK.resetRequests();

        run();

        assertThat(WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(H + "/share-results")))).as("checked again")
                .hasSize(1);
        assertThat(row()).containsEntry(STATUS, NOT_SHARED).containsEntry(GIVE_UP_CHECK, "UNVERIFIED")
                .containsEntry(FAILURE_CODE, "OUTCOME_NOT_CONFIRMED");
    }

    @Test
    @DisplayName("5 '', [$OURS1]: partly shared, unchanged: not settled, not given up, never resumed")
    void a_partly_shared_day_inside_the_budget_should_leave_the_row() {
        seed(5, NO_PARK);
        share(200, lines(OURS1));
        resumeSetUp();

        run();

        assertUnchanged(NO_PARK);
    }

    @Test
    @DisplayName("5 CONFLICT_PENDING, [$OURS1]: CONFLICT")
    void a_conflict_pending_row_partly_shared_should_be_conflict() {
        seed(5, CONFLICT_PENDING);
        share(200, lines(OURS1));

        run();

        assertThat(row()).containsEntry(STATUS, "CONFLICT");
    }

    @Test
    @DisplayName("5 ALL_TARGETS_SHARED_PENDING, [$OURS1]: unchanged, the read lag waited out")
    void an_all_targets_shared_pending_row_partly_shared_should_wait() {
        seed(5, ALL_TARGETS_SHARED_PENDING);
        share(200, lines(OURS1));

        run();

        assertUnchanged(ALL_TARGETS_SHARED_PENDING);
    }

    @ParameterizedTest(name = "31 ALL_TARGETS_SHARED_PENDING, {0}: SHARED_ELSEWHERE, UNATTRIBUTED, no check; "
            + "batch COMPLETED")
    @ValueSource(strings = {"200 []", "200 [$OURS1]", "503"})
    void an_all_targets_shared_pending_row_past_the_deadline_should_give_up_unattributed(final String answer) {
        seed(31, ALL_TARGETS_SHARED_PENDING);
        switch (answer) {
            case "200 []" -> share(200, NONE);
            case "200 [$OURS1]" -> share(200, lines(OURS1));
            default -> share(503, "{}");
        }

        run();

        assertThat(row()).containsEntry(STATUS, SHARED_ELSEWHERE).containsEntry(FAILURE_CODE, "UNATTRIBUTED")
                .containsEntry(GIVE_UP_CHECK, null);
        assertThat(batch()).containsEntry(STATUS, "COMPLETED");
    }

    @Test
    @DisplayName("31 '', 503: NOT_SHARED, UNVERIFIED, checked again on the next run")
    void a_failed_read_past_the_deadline_should_give_up_unverified() {
        seed(31, NO_PARK);
        share(503, "{}");

        run();

        assertThat(row()).containsEntry(STATUS, NOT_SHARED).containsEntry(GIVE_UP_CHECK, "UNVERIFIED");
        WIREMOCK.resetRequests();
        run();
        assertThat(WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(H + "/share-results")))).as("checked again")
                .hasSize(1);
    }

    @Test
    @DisplayName("5 '', 403: NOT_ELIGIBLE (NOT_PERMITTED)")
    void a_refused_read_should_be_not_eligible() {
        seed(5, NO_PARK);
        share(403, "{}");

        run();

        assertThat(row()).containsEntry(STATUS, "NOT_ELIGIBLE").containsEntry(FAILURE_CODE, "NOT_PERMITTED");
    }

    // ---------------------------------------------------------------- Resume and Save resend

    /** Asserts quickstart.md's resumed row: attempt 2, resumed, due now, slot 1 on both sides, version and targets kept. */
    private static void assertResumed(final String step, final String targetsBefore) {
        final Map<String, Object> row = row();
        assertThat(row).containsEntry(STATUS, "IN_PROGRESS").containsEntry(STEP, step).containsEntry(ATTEMPT, 2)
                .containsEntry(RESUMED, true).containsEntry("due", true).containsEntry("version_read", 3)
                .containsEntry("targets", targetsBefore).containsEntry("pending_defendant_id", null);
        assertThat(row.get("inflight_slot")).as("slot 1, free, held on both sides").isEqualTo(1)
                .isEqualTo(row.get("held_slot"));
    }

    private static String targets() {
        return client.sql("SELECT read_targets::text FROM bulk_resulting_hearing").query(String.class).single();
    }

    @Test
    @DisplayName("Resume: the record names this batch at 4, the draft at 4, the day not shared: IN_PROGRESS at "
            + "DRAFT_SAVED in attempt 2, due now, holding slot 1")
    void resume_should_continue_at_the_saved_draft() {
        seed(5, NO_PARK);
        resumeSetUp();
        share(200, NONE);
        final String before = targets();

        run();

        assertResumed("DRAFT_SAVED", before);
    }

    @Test
    @DisplayName("Resume with the defendant confirmed: ATTENDANCE_SENT with no defendant awaited")
    void resume_with_the_defendant_confirmed_should_continue_at_attendance() {
        seed(5, NO_PARK);
        client.sql("UPDATE bulk_resulting_hearing SET confirmed_defendant_ids = '{55555555-5555-4555-8555-000000000001}'")
                .update();
        resumeSetUp();
        share(200, NONE);
        final String before = targets();

        run();

        assertResumed("ATTENDANCE_SENT", before);
    }

    @Test
    @DisplayName("Resume: partly shared ([$OURS1]) or without the ownership record, not resumed")
    void resume_should_not_happen_partly_shared_or_without_the_record() {
        seed(5, NO_PARK);
        resumeSetUp();
        share(200, lines(OURS1));
        run();
        assertUnchanged(NO_PARK);

        seed(5, NO_PARK);
        resumeSetUp();
        client.sql("DELETE FROM bulk_draft_owner").update();
        WIREMOCK.resetAll();
        stub("draft-result", "get-draft-result-v2", 200, """
                {"version": 4, "resultLines": {
                  "05927c31-b43d-3e4e-ac5b-5a3b4ed3f9aa": {}, "b994a5fa-d901-3a38-b4aa-5d52854f42f2": {}}}""");
        share(200, NONE);
        run();
        assertUnchanged(NO_PARK);
    }

    @Test
    @DisplayName("Save resend: at DRAFT_SENT, no record, the draft still at 3, the day not shared: IN_PROGRESS at "
            + "READ in attempt 2, version_read 3, due now")
    void save_resend_should_step_back_to_read() {
        seed(5, NO_PARK);
        client.sql("UPDATE bulk_resulting_hearing SET step = 'DRAFT_SENT'").update();
        stub("draft-result", "get-draft-result-v2", 200,
                "{\"version\": 3, \"resultLines\": {\"aaaaaaaa-aaaa-4aaa-8aaa-000000000009\": {}}}");
        share(200, NONE);
        final String before = targets();

        run();

        assertResumed("READ", before);
        assertThat(client.sql("SELECT count(*) FROM bulk_draft_owner").query(Integer.class).single())
                .as("no ownership record written").isZero();
    }

    @Test
    @DisplayName("Save resend: with the draft at 4 instead, not resumed; UNCONFIRMED until given up NOT_SHARED")
    void save_resend_should_not_happen_with_the_draft_at_the_next_version() {
        seed(5, NO_PARK);
        client.sql("UPDATE bulk_resulting_hearing SET step = 'DRAFT_SENT'").update();
        stub("draft-result", "get-draft-result-v2", 200,
                "{\"version\": 4, \"resultLines\": {\"aaaaaaaa-aaaa-4aaa-8aaa-000000000009\": {}}}");
        share(200, NONE);

        run();

        assertUnchanged(NO_PARK);
        client.sql("""
                UPDATE bulk_resulting_hearing
                   SET first_unconfirmed_at = first_unconfirmed_at - interval '26 minutes',
                       last_unconfirmed_at = last_unconfirmed_at - interval '26 minutes'""").update();

        run();

        assertThat(row()).containsEntry(STATUS, NOT_SHARED).containsEntry(FAILURE_CODE, "OUTCOME_NOT_CONFIRMED")
                .containsEntry(STEP, "DRAFT_SENT");
    }
}

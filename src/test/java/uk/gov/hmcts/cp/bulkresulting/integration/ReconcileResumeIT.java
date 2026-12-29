package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.batch.RunFence;
import uk.gov.hmcts.cp.bulkresulting.config.PipelineProperties;
import uk.gov.hmcts.cp.bulkresulting.config.ReconcileConfiguration;
import uk.gov.hmcts.cp.bulkresulting.config.ReconcileProperties;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RowDecision;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunCounts;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunCutOffException;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLock;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunOutcome;
import uk.gov.hmcts.cp.bulkresulting.reconcile.UnconfirmedRow;
import uk.gov.hmcts.cp.bulkresulting.scheduling.JdbcRunLock;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineInvariants;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 006 User Story 4: an UNCONFIRMED hearing, not shared, resumed once at the step where it stopped, or its save
 * sent again (FR-016 to FR-018a, FR-020; data-model.md, Resume and Save resend). Reconcile is the real runner from
 * the context, called directly under a lease from the context's lock; 004's poller and worker then run the resumed
 * row with dispatch {@code unguarded}, so the commands each resume leads to are seen in WireMock; 005's outcomes
 * (a confirmed attendance, a park) are written as 005 writes them. On the decided ownership evidence (TA decision:
 * decided 19 Dec 2026, confirmed 22 Dec 2026) a row past its save is resumed only with 005's record naming this batch
 * at {@code version_read + 1}; a save resend needs none and writes none. The batch, its hearing day and its
 * submitter are {@link PipelineRows}'; two defendants are read, D1 then D2. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.pipeline.dispatch=unguarded", "bulkresulting.pipeline.poll-interval=1h"})
@Import(ReconcileResumeIT.CountingObserver.class)
@DisplayName("Resume once at the step where it stopped, and the save resend (US4; FR-016 to FR-018a, FR-020)")
class ReconcileResumeIT {

    private static final String COMMANDS = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final String QUERY = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String ATTENDANCE_TYPE =
            "application/vnd.hearing.update-defendant-attendance-on-hearing-day+json";
    private static final String SAVE_TYPE = "application/vnd.hearing.save-draft-result-v2+json";
    private static final String SHARE_TYPE = "application/vnd.hearing.shared-results+json";
    private static final UUID BULK = PipelineRows.BULK;
    private static final UUID USER = PipelineRows.USER;
    private static final UUID D1 = PipelineRows.D1;
    private static final UUID D2 = PipelineRows.D2;
    private static final UUID OTHER_BULK = UUID.fromString("b0000000-0000-4000-8000-000000000e99");
    private static final String DAY = PipelineRows.DAY;
    private static final int READ = 3;
    private static final String NOT_SHARED = "{\"resultLines\": []}";
    private static final String STATUS = "status";
    private static final String STEP = "step";
    private static final String STILL_UNCONFIRMED = "UNCONFIRMED";
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final String ATTENDANCE_SENT = "ATTENDANCE_SENT";
    private static final String RESUMED = "resumed";
    private static final String SLOT = "inflight_slot";
    /** First and last UNCONFIRMED this long ago: past the 60 s settle delay, within the 30-minute budget. */
    private static final String SETTLED = "interval '5 minutes'";
    private static final AtomicReference<RunCounts> FINISHED = new AtomicReference<>();
    private static final Duration AT_MOST = Duration.ofSeconds(20);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions());

    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private PipelinePoller poller;
    @Autowired
    private ReconcileRunner runner;
    @Autowired
    private RunLock lock;
    @Autowired
    private JdbcReconcileStore store;
    @Autowired
    private RunFence fence;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private PipelineObserver pipelineObserver;
    @Autowired
    private ReconcileProperties reconcile;
    @Autowired
    private PipelineProperties pipeline;
    @Autowired
    private DataSource dataSource;

    /** Replaces the no-op default: keeps the counts of the last run. */
    @TestConfiguration(proxyBeanMethods = false)
    static class CountingObserver {

        @Bean
        ReconcileObserver countingReconcileObserver() {
            return new ReconcileObserver() {
                @Override
                public void runFinished(final UUID runId, final RunOutcome outcome, final Instant start,
                                        final Instant end, final RunCounts counts) {
                    FINISHED.set(counts);
                }
            };
        }
    }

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
        WIREMOCK.stubFor(post(urlPathMatching(COMMANDS + "(/.*)?")).willReturn(aResponse().withStatus(202)));
        WIREMOCK.stubFor(get(urlPathEqualTo(PipelineRows.DEFINITIONS_PATH))
                .withQueryParam("originalText", equalTo("WDN")).willReturn(okJson(PipelineRows.DEFINITIONS)));
        FINISHED.set(null);
        jdbc.sql("DELETE FROM bulk_job_lock").update();
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
        PipelineRows.clear(jdbc);
        PipelineRows.batch(jdbc, "NOT_PRESENT");
    }

    @AfterEach
    void invariants() {
        PipelineInvariants.check(jdbc, 10);
    }

    // ---------------------------------------------------------------- seeding

    /**
     * An UNCONFIRMED row of the batch, read at version 3 with D1 and D2, attempt 1, first and last UNCONFIRMED
     * five minutes ago, at row version 3, with the attempt-1 command state given and a repeat marker on an
     * attendance.
     */
    private void unconfirmed(final UUID hearing, final String step, final UUID[] confirmed, final UUID pending,
                             final String command, final String... shares) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, read_targets,
                                                            version_read, confirmed_defendant_ids, pending_defendant_id,
                                                            command_correlation_id, share_correlation_ids,
                                                            repeat_used_correlation_id, attempts, step_started_at,
                                                            first_unconfirmed_at, last_unconfirmed_at, updated_at,
                                                            row_version)
                        VALUES (:b, :h, 'UNCONFIRMED', :step, 1, CAST(:t AS jsonb), :v, :confirmed, :pending, :command,
                                :shares, CASE WHEN CAST(:step AS text) = 'ATTENDANCE_SENT' THEN :command END, 2,
                                now() - interval '7 minutes', now() - %1$s, now() - %1$s,
                                now() - interval '4 minutes', 3)""".formatted(SETTLED))
                .param("b", BULK).param("h", hearing).param(STEP, step).param("t", PipelineRows.TARGETS)
                .param("v", READ).param("confirmed", confirmed).param("pending", pending).param("command", command)
                .param("shares", shares).update();
    }

    /** Stopped awaiting D2's attendance, D1's confirmed, 005's record naming the batch at version 4. */
    private UUID stoppedAtSecondAttendance() {
        final UUID hearing = UUID.randomUUID();
        unconfirmed(hearing, ATTENDANCE_SENT, new UUID[] {D1}, D2, id(1, hearing, "att:" + D2));
        hearing(hearing).owned(BULK, READ + 1);
        return hearing;
    }

    /** Stopped at its save, attempt 1's save unconfirmed, no record. */
    private UUID stoppedAtSave() {
        final UUID hearing = UUID.randomUUID();
        unconfirmed(hearing, "DRAFT_SENT", new UUID[0], null, PipelineRows.saveId(hearing));
        return hearing;
    }

    private Hearing hearing(final UUID hearingId) {
        return new Hearing(hearingId);
    }

    /** One hearing's fixtures: hearing's answers and 005's record. */
    private final class Hearing {

        private final UUID id;

        private Hearing(final UUID id) {
            this.id = id;
        }

        /** 005's record of a confirmed save: the batch given at the version given. */
        private Hearing owned(final UUID bulkId, final int version) {
            jdbc.sql("""
                            INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
                            VALUES (:h, CAST(:d AS date), :v, :b)""")
                    .param("h", id).param("d", DAY).param("v", version).param("b", bulkId).update();
            return this;
        }

        /** Hearing's share result for the day, answered to the submitter only. */
        private Hearing share(final String body) {
            WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + id + "/" + DAY + "/share-results"))
                    .withHeader("CJSCPPUID", equalTo(USER.toString())).willReturn(okJson(body)));
            return this;
        }

        /** Hearing's draft for the day, answered to the submitter only. */
        private Hearing draft(final String body) {
            WIREMOCK.stubFor(get(urlPathEqualTo(draftPath(id)))
                    .withHeader("CJSCPPUID", equalTo(USER.toString())).willReturn(okJson(body)));
            return this;
        }
    }

    private static String draftPath(final UUID hearing) {
        return QUERY + hearing + "/" + DAY + "/draft-result";
    }

    /** A draft saved at the version given, with one line. */
    private static String versioned(final int version) {
        return "{\"version\": %d, \"resultLines\": {\"%s\": {}}}".formatted(version, UUID.randomUUID());
    }

    /** A command's correlation id for the hearing in the attempt given. */
    private static String id(final int attempt, final UUID hearing, final String command) {
        return BULK + ":" + hearing + ":" + DAY + ":" + attempt + ":" + command;
    }

    // ---------------------------------------------------------------- running and reading

    /** One run under a fresh lease, completed, sending no command; its counts. */
    private RunCounts run() {
        final RunLease lease = lock.acquire().orElseThrow();
        try {
            assertThat(runner.run(lease)).as("the run completes").isEqualTo(RunOutcome.COMPLETED);
        } finally {
            lock.release(lease);
            jdbc.sql("DELETE FROM bulk_job_lock").update();
        }
        assertThat(WIREMOCK.findAll(postRequestedFor(anyUrl()))).as("reconcile sends no command").isEmpty();
        return FINISHED.get();
    }

    /** A store call under a fresh lease. */
    private <T> T underLease(final Function<RunLease, T> call) {
        final RunLease lease = lock.acquire().orElseThrow();
        try {
            return call.apply(lease);
        } finally {
            lock.release(lease);
            jdbc.sql("DELETE FROM bulk_job_lock").update();
        }
    }

    /** The row as the store's candidate query reads it. */
    private UnconfirmedRow candidate(final UUID hearing) {
        return store.unconfirmed().stream().filter(row -> row.hearingId().equals(hearing)).findFirst().orElseThrow();
    }

    private Map<String, Object> row(final UUID hearing) {
        return jdbc.sql("""
                        SELECT h.status, h.step, h.attempt, h.version_read, h.read_targets::text AS read_targets,
                               array_to_string(h.confirmed_defendant_ids, ',') AS confirmed,
                               array_to_string(h.share_correlation_ids, ',') AS share_ids,
                               h.pending_defendant_id, h.command_correlation_id, h.repeat_used_correlation_id,
                               h.attempts, h.step_started_at, h.claim_token, h.claim_owner, h.claim_expires_at,
                               h.claim_deadline_at, h.failure_code, h.failure_detail, h.row_version, h.inflight_slot,
                               h.resumed_at IS NOT NULL AS resumed, h.next_attempt_at <= now() AS due,
                               h.next_attempt_at = h.resumed_at AS due_at_resume,
                               h.updated_at > now() - interval '1 minute' AS updated_recently,
                               h.first_unconfirmed_at, h.last_unconfirmed_at,
                               s.token_id AS held_slot, s.taken_at = h.resumed_at AS taken_at_resume
                        FROM bulk_resulting_hearing h
                        LEFT JOIN bulk_inflight s ON s.hearing_id = h.hearing_id AND s.bulk_id = h.bulk_id
                        WHERE h.hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    private static List<LoggedRequest> attendances() {
        return WIREMOCK.findAll(postRequestedFor(urlPathEqualTo(COMMANDS)));
    }

    private static List<LoggedRequest> toHearing(final UUID hearing) {
        return WIREMOCK.findAll(postRequestedFor(urlPathEqualTo(COMMANDS + "/" + hearing + "/" + DAY)));
    }

    private static int draftReads(final UUID hearing) {
        return WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(draftPath(hearing)))).size();
    }

    private int owners() {
        return jdbc.sql("SELECT count(*) FROM bulk_draft_owner").query(Integer.class).single();
    }

    private int slotsHeld() {
        return PipelineInvariants.held(jdbc);
    }

    /** Hearing answers 005 has applied: the attendance of the defendant given confirmed. */
    private void confirm(final UUID hearing, final UUID defendant) {
        PipelineRows.confirm(jdbc, hearing, defendant);
    }

    private static String attendanceBody(final UUID hearing, final UUID defendant) {
        return """
                {"hearingId": "%s", "defendantId": "%s", "attendanceDay": {"day": "%s", "attendanceType": "NOT_PRESENT"}}"""
                .formatted(hearing, defendant, DAY);
    }

    // ---------------------------------------------------------------- resume past the save

    @Nested
    @DisplayName("Resume past a save 005 confirmed (sc 1 to 3, edge case)")
    class PastTheSave {

        @Test
        @DisplayName("Sc 1, 2: stopped at D2's attendance, D1's confirmed: IN_PROGRESS at ATTENDANCE_SENT in attempt 2, "
                + "due now, on the lowest free slot, what it read kept; then only D2's attendance, then the share")
        void stopped_at_the_second_attendance_should_resume_and_send_only_that_attendance_then_the_share() {
            final UUID hearing = stoppedAtSecondAttendance();
            hearing(hearing).share(NOT_SHARED).draft(versioned(READ + 1));
            final Map<String, Object> before = row(hearing);

            final RunCounts counts = run();

            assertThat(counts.resumed()).as("counted as resumed").isEqualTo(1);
            final Map<String, Object> resumed = row(hearing);
            assertThat(resumed).containsEntry(STATUS, IN_PROGRESS).containsEntry(STEP, ATTENDANCE_SENT)
                    .containsEntry("attempt", 2).containsEntry("version_read", READ)
                    .containsEntry("read_targets", before.get("read_targets")).containsEntry("confirmed", D1.toString())
                    .containsEntry("share_ids", "").containsEntry("pending_defendant_id", null)
                    .containsEntry("command_correlation_id", null).containsEntry("repeat_used_correlation_id", null)
                    .containsEntry("attempts", 0).containsEntry("step_started_at", null)
                    .containsEntry("claim_token", null).containsEntry("claim_owner", null)
                    .containsEntry("claim_expires_at", null).containsEntry("claim_deadline_at", null)
                    .containsEntry("failure_code", null).containsEntry("row_version", 4)
                    .containsEntry(RESUMED, true).containsEntry("due", true).containsEntry("due_at_resume", true)
                    .containsEntry("updated_recently", true)
                    .containsEntry("first_unconfirmed_at", before.get("first_unconfirmed_at"))
                    .containsEntry("last_unconfirmed_at", before.get("last_unconfirmed_at"));
            assertThat(resumed.get(SLOT)).as("the lowest free slot, on the row").isEqualTo(1);
            assertThat(resumed.get("held_slot")).as("and on the slot, held by this row").isEqualTo(1);
            assertThat(resumed.get("taken_at_resume")).as("taken at the decision time").isEqualTo(true);
            assertThat(owners()).as("no ownership record written").isEqualTo(1);

            poller.poll();

            assertThat(attendances()).as("D2's attendance only, in attempt 2").hasSize(1);
            WIREMOCK.verify(postRequestedFor(urlPathEqualTo(COMMANDS))
                    .withHeader("Content-Type", equalTo(ATTENDANCE_TYPE))
                    .withHeader("CJSCPPUID", equalTo(USER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(id(2, hearing, "att:" + D2)))
                    .withRequestBody(equalToJson(attendanceBody(hearing, D2))));
            confirm(hearing, D2);
            poller.poll();
            assertThat(attendances()).as("D1's attendance is never sent again").hasSize(1);
            assertThat(toHearing(hearing)).as("then the share").hasSize(1);
            WIREMOCK.verify(postRequestedFor(urlPathEqualTo(COMMANDS + "/" + hearing + "/" + DAY))
                    .withHeader("Content-Type", equalTo(SHARE_TYPE))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(id(2, hearing, "share"))));
        }

        @Test
        @DisplayName("Edge case: a clerk's attendance recorded since bulk's: kept for the confirmed D1 (none sent), "
                + "overwritten for D2 by the batch's attendance")
        void a_clerks_attendance_should_be_kept_for_a_confirmed_defendant_and_overwritten_for_the_other() {
            final UUID hearing = stoppedAtSecondAttendance();
            hearing(hearing).share(NOT_SHARED).draft(versioned(READ + 1));
            WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + hearing)).willReturn(okJson("""
                    {"hearing": {"id": "%1$s", "defendantAttendance": [
                      {"defendantId": "%2$s", "attendanceDays": [{"day": "%4$s", "attendanceType": "IN_PERSON"}]},
                      {"defendantId": "%3$s", "attendanceDays": [{"day": "%4$s", "attendanceType": "IN_PERSON"}]}]}}"""
                    .formatted(hearing, D1, D2, DAY))));

            run();
            poller.poll();

            assertThat(attendances()).hasSize(1);
            assertThat(attendances().getFirst().getBodyAsString()).as("the batch's choice for D2, not the clerk's")
                    .contains(D2.toString()).contains("NOT_PRESENT").doesNotContain(D1.toString());
        }

        @Test
        @DisplayName("Stopped at D1's attendance, none confirmed: resumed at DRAFT_SAVED, so D1's attendance is sent")
        void stopped_at_the_first_attendance_should_resume_at_the_saved_draft() {
            final UUID hearing = UUID.randomUUID();
            unconfirmed(hearing, ATTENDANCE_SENT, new UUID[0], D1, id(1, hearing, "att:" + D1));
            hearing(hearing).owned(BULK, READ + 1).share(NOT_SHARED).draft(versioned(READ + 1));

            run();

            assertThat(row(hearing)).containsEntry(STATUS, IN_PROGRESS).containsEntry(STEP, "DRAFT_SAVED")
                    .containsEntry("attempt", 2).containsEntry("confirmed", "").containsEntry(RESUMED, true);
            poller.poll();
            WIREMOCK.verify(1, postRequestedFor(urlPathEqualTo(COMMANDS))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(id(2, hearing, "att:" + D1))));
        }

        @Test
        @DisplayName("Sc 3: stopped at its share, every defendant confirmed: only the share again, under a new id, "
                + "attempt 1's share id kept")
        void stopped_at_its_share_should_send_only_the_share_under_a_new_id() {
            final UUID hearing = UUID.randomUUID();
            final String firstShare = id(1, hearing, "share");
            unconfirmed(hearing, "SHARE_SENT", new UUID[] {D1, D2}, null, firstShare, firstShare);
            hearing(hearing).owned(BULK, READ + 1).share(NOT_SHARED).draft(versioned(READ + 1));

            run();

            assertThat(row(hearing)).containsEntry(STATUS, IN_PROGRESS).containsEntry(STEP, ATTENDANCE_SENT)
                    .containsEntry("attempt", 2).containsEntry("confirmed", D1 + "," + D2)
                    .containsEntry("share_ids", firstShare).containsEntry("command_correlation_id", null);
            poller.poll();
            assertThat(attendances()).as("no attendance sent again").isEmpty();
            assertThat(toHearing(hearing)).as("only the share").hasSize(1);
            WIREMOCK.verify(postRequestedFor(urlPathEqualTo(COMMANDS + "/" + hearing + "/" + DAY))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(id(2, hearing, "share"))));
            assertThat(row(hearing).get("share_ids")).as("the new id appended to the kept one")
                    .isEqualTo(firstShare + "," + id(2, hearing, "share"));
        }

        @Test
        @DisplayName("A row whose F and L are not yet recorded keeps its effective times, persisted by the resume")
        void the_effective_unconfirmed_times_should_be_persisted() {
            final UUID hearing = stoppedAtSecondAttendance();
            hearing(hearing).share(NOT_SHARED).draft(versioned(READ + 1));
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing SET first_unconfirmed_at = NULL, last_unconfirmed_at = NULL,
                                   updated_at = now() - interval '6 minutes' WHERE hearing_id = :h""")
                    .param("h", hearing).update();
            final Object updated = jdbc.sql("SELECT updated_at FROM bulk_resulting_hearing WHERE hearing_id = :h")
                    .param("h", hearing).query().singleValue();

            run();

            assertThat(row(hearing)).containsEntry(RESUMED, true).containsEntry("first_unconfirmed_at", updated)
                    .containsEntry("last_unconfirmed_at", updated);
        }

        @Test
        @DisplayName("A worker that claimed the resumed row and stopped before its send: the claim expires, the row is "
                + "claimed again and the attendance sent once")
        void a_crash_after_the_claim_and_before_the_send_should_send_once_on_the_next_claim() {
            final UUID hearing = stoppedAtSecondAttendance();
            hearing(hearing).share(NOT_SHARED).draft(versioned(READ + 1));
            run();
            assertThat(row(hearing)).containsEntry(RESUMED, true);
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing
                               SET claim_owner = 'stopped-worker', claim_token = gen_random_uuid(),
                                   claim_deadline_at = now() - interval '2 seconds',
                                   claim_expires_at = now() - interval '1 second'
                             WHERE hearing_id = :h""")
                    .param("h", hearing).update();

            poller.poll();
            poller.poll();

            WIREMOCK.verify(1, postRequestedFor(urlPathEqualTo(COMMANDS))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(id(2, hearing, "att:" + D2))));
        }
    }

    // ---------------------------------------------------------------- the save resend

    @Nested
    @DisplayName("Save resend (sc 4, 5; FR-017a, FR-018a)")
    class SaveResend {

        @Test
        @DisplayName("Sc 4: hearing's draft still at the version read: READ in attempt 2, the save sent at the version "
                + "read plus one, no ownership record written or needed")
        void a_draft_still_at_the_version_read_should_send_the_save_again() {
            final UUID hearing = stoppedAtSave();
            hearing(hearing).share(NOT_SHARED).draft(versioned(READ));

            final RunCounts counts = run();

            assertThat(counts.savesResent()).as("counted as a save resent").isEqualTo(1);
            final Map<String, Object> resent = row(hearing);
            assertThat(resent).containsEntry(STATUS, IN_PROGRESS).containsEntry(STEP, "READ").containsEntry("attempt", 2)
                    .containsEntry("version_read", READ).containsEntry("command_correlation_id", null)
                    .containsEntry("attempts", 0).containsEntry("step_started_at", null).containsEntry(RESUMED, true)
                    .containsEntry("due", true).containsEntry("row_version", 4);
            assertThat(resent.get(SLOT)).as("a slot, both sides").isEqualTo(1)
                    .isEqualTo(resent.get("held_slot"));
            poller.poll();
            assertThat(toHearing(hearing)).as("the save, once").hasSize(1);
            WIREMOCK.verify(postRequestedFor(urlPathEqualTo(COMMANDS + "/" + hearing + "/" + DAY))
                    .withHeader("Content-Type", equalTo(SAVE_TYPE))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(id(2, hearing, "save")))
                    .withRequestBody(equalToJson("{\"version\": 4}", true, true)));
            assertThat(owners()).as("no ownership record written").isZero();
        }

        @Test
        @DisplayName("Sc 4: the targets answer with the version read 0: the save sent again at version 1")
        void the_targets_answer_with_version_read_zero_should_send_the_save_at_version_one() {
            final UUID hearing = stoppedAtSave();
            jdbc.sql("UPDATE bulk_resulting_hearing SET version_read = 0 WHERE hearing_id = :h").param("h", hearing)
                    .update();
            hearing(hearing).share(NOT_SHARED).draft("{\"targets\": [{\"offenceId\": \"%s\"}]}"
                    .formatted("f0000000-0000-4000-8000-000000000001"));

            run();
            poller.poll();

            WIREMOCK.verify(1, postRequestedFor(urlPathEqualTo(COMMANDS + "/" + hearing + "/" + DAY))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(id(2, hearing, "save")))
                    .withRequestBody(equalToJson("{\"version\": 1}", true, true)));
        }

        @Test
        @DisplayName("Sc 5: a draft at the version read plus one with no record: not resumed, no record written, given "
                + "up NOT_SHARED at its deadline")
        void a_draft_at_the_next_version_should_not_be_resumed_and_be_given_up_at_its_deadline() {
            final UUID hearing = stoppedAtSave();
            hearing(hearing).share(NOT_SHARED).draft(versioned(READ + 1));

            run();

            assertThat(row(hearing)).containsEntry(STATUS, STILL_UNCONFIRMED).containsEntry(RESUMED, false)
                    .containsEntry("row_version", 3).containsEntry(SLOT, null);
            assertThat(slotsHeld()).isZero();
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing SET first_unconfirmed_at = now() - interval '31 minutes',
                                   last_unconfirmed_at = now() - interval '31 minutes' WHERE hearing_id = :h""")
                    .param("h", hearing).update();

            run();

            assertThat(row(hearing)).containsEntry(STATUS, "NOT_SHARED")
                    .containsEntry("failure_code", "OUTCOME_NOT_CONFIRMED").containsEntry(RESUMED, false);
            assertThat(owners()).as("no ownership record, ever").isZero();
        }

        @Test
        @DisplayName("A resent save refused (VERSION \"101\") and parked CONFLICT_PENDING by 005, its budget ended: "
                + "neither given up nor CONFLICT before the settle delay has passed again, then CONFLICT, and never "
                + "resumed again")
        void a_resent_save_parked_conflict_pending_should_wait_the_settle_delay_again() {
            final UUID hearing = stoppedAtSave();
            hearing(hearing).share(NOT_SHARED).draft(versioned(READ));
            run();
            poller.poll();
            assertThat(toHearing(hearing)).as("the save sent again").hasSize(1);
            WIREMOCK.resetRequests();
            // 005's park on the resend's VERSION "101", as JdbcOutcomeTransactions.park writes it.
            jdbc.sql("UPDATE bulk_inflight SET bulk_id = NULL, hearing_id = NULL, taken_at = NULL WHERE hearing_id = :h")
                    .param("h", hearing).update();
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing
                               SET status = 'UNCONFIRMED', failure_code = 'CONFLICT_PENDING',
                                   failure_detail = 'synthetic park detail', inflight_slot = NULL,
                                   claim_owner = NULL, claim_token = NULL, claim_expires_at = NULL,
                                   claim_deadline_at = NULL, next_attempt_at = NULL, last_unconfirmed_at = now(),
                                   row_version = row_version + 1, updated_at = now()
                             WHERE hearing_id = :h""")
                    .param("h", hearing).update();
            // First UNCONFIRMED longer ago than the 30-minute budget, so only the settle delay holds the give-up.
            jdbc.sql("UPDATE bulk_resulting_hearing SET first_unconfirmed_at = now() - interval '31 minutes'"
                    + " WHERE hearing_id = :h").param("h", hearing).update();

            final RunCounts withinTheDelay = run();

            assertThat(row(hearing)).as("within the settle delay of the park").containsEntry(STATUS, STILL_UNCONFIRMED)
                    .containsEntry("failure_code", "CONFLICT_PENDING");
            assertThat(withinTheDelay.carriedForward()).as("left unchanged by its decision, no give-up tried and lost")
                    .isZero();
            jdbc.sql("UPDATE bulk_resulting_hearing SET last_unconfirmed_at = now() - interval '2 minutes'"
                    + " WHERE hearing_id = :h").param("h", hearing).update();

            run();

            assertThat(row(hearing)).containsEntry(STATUS, "CONFLICT").containsEntry("attempt", 2);
        }
    }

    // ---------------------------------------------------------------- never resumed

    @Nested
    @DisplayName("Not resumed (sc 7 to 9; FR-011, FR-018, FR-020)")
    class NotResumed {

        @Test
        @DisplayName("Sc 8: a competing clerk's save at the version (another writer's draft): not resumed")
        void a_competing_clerk_save_should_not_be_resumed() {
            final UUID hearing = stoppedAtSave();
            hearing(hearing).share(NOT_SHARED).draft("{\"body\": \"H4sIAAAAAAAA\", \"__metadata__\": {\"version\": 1}}");

            run();

            assertThat(row(hearing)).containsEntry(STATUS, STILL_UNCONFIRMED).containsEntry(RESUMED, false)
                    .containsEntry("row_version", 3);
            assertThat(slotsHeld()).isZero();
        }

        @Test
        @DisplayName("Sc 8: past its save with the draft at the version written but no record: not resumed, and no "
                + "draft read made (no candidate; no draft-match resume)")
        void past_the_save_with_no_record_should_not_be_read_or_resumed() {
            final UUID hearing = UUID.randomUUID();
            unconfirmed(hearing, ATTENDANCE_SENT, new UUID[] {D1}, D2, id(1, hearing, "att:" + D2));
            hearing(hearing).share(NOT_SHARED).draft(versioned(READ + 1));

            run();

            assertThat(row(hearing)).containsEntry(STATUS, STILL_UNCONFIRMED).containsEntry(RESUMED, false);
            assertThat(draftReads(hearing)).as("no draft read for a row that is no candidate").isZero();
        }

        @Test
        @DisplayName("Sc 8: a partly shared day never resumes, and has no draft read")
        void a_partly_shared_day_should_not_resume() {
            final UUID hearing = stoppedAtSecondAttendance();
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing
                               SET read_targets = CAST(:t AS jsonb) WHERE hearing_id = :h""")
                    .param("t", """
                            [{"caseId": "c0000000-0000-4000-8000-000000000001",
                              "defendants": [{"defendantId": "%s", "offenceIds": ["f0000000-0000-4000-8000-000000000001",
                                                                                   "f0000000-0000-4000-8000-000000000002"]},
                                             {"defendantId": "%s", "offenceIds": []}]}]""".formatted(D1, D2))
                    .param("h", hearing).update();
            hearing(hearing).share("""
                    {"resultLines": [{"resultLineId": "%s", "offenceId": "f0000000-0000-4000-8000-000000000001",
                                      "sharedDate": "%s", "delegatedPowers": {"userId": "%s"}}]}"""
                    .formatted(UUID.randomUUID(), DAY, UUID.randomUUID())).draft(versioned(READ + 1));

            run();

            assertThat(row(hearing)).containsEntry(STATUS, STILL_UNCONFIRMED).containsEntry(RESUMED, false);
            assertThat(draftReads(hearing)).isZero();
        }

        @Test
        @DisplayName("Sc 7: a resumed row UNCONFIRMED again is never resumed again, and its budget still counts from "
                + "its first UNCONFIRMED")
        void a_resumed_row_unconfirmed_again_should_never_be_resumed_again() {
            final UUID hearing = stoppedAtSecondAttendance();
            hearing(hearing).share(NOT_SHARED).draft(versioned(READ + 1));
            final Object first = row(hearing).get("first_unconfirmed_at");
            run();
            assertThat(row(hearing)).containsEntry(RESUMED, true);
            // 004's poller moves it back to UNCONFIRMED once its wait runs out, freeing its slot (FR-003).
            jdbc.sql("UPDATE bulk_inflight SET bulk_id = NULL, hearing_id = NULL, taken_at = NULL WHERE hearing_id = :h")
                    .param("h", hearing).update();
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing
                               SET status = 'UNCONFIRMED', inflight_slot = NULL, next_attempt_at = NULL,
                                   last_unconfirmed_at = now() - interval '2 minutes', row_version = row_version + 1
                             WHERE hearing_id = :h""")
                    .param("h", hearing).update();
            WIREMOCK.resetRequests();

            final RunCounts counts = run();

            assertThat(counts.resumed()).isZero();
            assertThat(row(hearing)).containsEntry(STATUS, STILL_UNCONFIRMED).containsEntry("attempt", 2)
                    .containsEntry("first_unconfirmed_at", first);
            assertThat(draftReads(hearing)).as("no draft read: never a candidate again").isZero();
        }

        @Test
        @DisplayName("Sc 9: its budget ended: never resumed")
        void a_row_whose_budget_has_ended_should_never_be_resumed() {
            final UUID hearing = stoppedAtSecondAttendance();
            hearing(hearing).share(NOT_SHARED).draft(versioned(READ + 1));
            jdbc.sql("UPDATE bulk_resulting_hearing SET first_unconfirmed_at = now() - interval '31 minutes'"
                    + " WHERE hearing_id = :h").param("h", hearing).update();

            run();

            assertThat(row(hearing)).containsEntry(RESUMED, false);
            assertThat(draftReads(hearing)).isZero();
        }
    }

    // ---------------------------------------------------------------- slots

    @Nested
    @DisplayName("Slots (sc 6, 10)")
    class Slots {

        /** Holds the slots given with not-due IN_PROGRESS rows of another batch. */
        private void hold(final int from, final int to) {
            jdbc.sql("""
                            INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                        hearing_date, template, attendance_type, court_clerk, status,
                                                        hearing_count, template_validation_mode)
                            VALUES (:b, :u, 'hash', '11111111-1111-4111-8111-111111111111', DATE '2026-12-01',
                                    DATE '2026-12-01', CAST(:t AS jsonb), 'NOT_PRESENT', CAST(:c AS jsonb),
                                    'IN_PROGRESS', 1, 'enforce')
                            ON CONFLICT DO NOTHING""")
                    .param("b", OTHER_BULK).param("u", USER).param("t", PipelineRows.TEMPLATE)
                    .param("c", PipelineRows.CLERK).update();
            for (int slot = from; slot <= to; slot++) {
                final UUID holder = UUID.randomUUID();
                jdbc.sql("""
                                INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt,
                                                                    read_targets, version_read, next_attempt_at)
                                VALUES (:b, :h, 'IN_PROGRESS', 'DRAFT_SENT', 1, CAST(:t AS jsonb), 0,
                                        now() + interval '1 hour')""")
                        .param("b", OTHER_BULK).param("h", holder).param("t", PipelineRows.TARGETS).update();
                jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :s")
                        .param("b", OTHER_BULK).param("h", holder).param("s", slot).update();
                jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :s WHERE hearing_id = :h")
                        .param("s", slot).param("h", holder).update();
            }
        }

        @Test
        @DisplayName("Sc 6: no slot free: resumed with none, due; never run without one; takes one at a later claim")
        void with_no_slot_free_the_row_should_wait_for_one() {
            hold(1, 10);
            final UUID hearing = stoppedAtSecondAttendance();
            hearing(hearing).share(NOT_SHARED).draft(versioned(READ + 1));

            run();

            assertThat(row(hearing)).containsEntry(STATUS, IN_PROGRESS).containsEntry(RESUMED, true)
                    .containsEntry("due", true).containsEntry(SLOT, null).containsEntry("held_slot", null);
            poller.poll();
            assertThat(attendances()).as("never run without a slot").isEmpty();
            final UUID holder = jdbc.sql("SELECT hearing_id FROM bulk_inflight WHERE token_id = 3").query(UUID.class)
                    .single();
            jdbc.sql("UPDATE bulk_inflight SET bulk_id = NULL, hearing_id = NULL, taken_at = NULL WHERE token_id = 3")
                    .update();
            jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = NULL, status = 'SUCCESS' WHERE hearing_id = :h")
                    .param("h", holder).update();

            poller.poll();

            WIREMOCK.verify(1, postRequestedFor(urlPathEqualTo(COMMANDS))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(id(2, hearing, "att:" + D2))));
            assertThat(row(hearing).get(SLOT)).as("the slot freed").isEqualTo(3);
        }

        @Test
        @DisplayName("Sc 10: the cap lowered from 10 to 5 with slots 1 to 5 held: no slot above 5 taken")
        void with_the_cap_lowered_no_slot_above_it_should_be_taken() {
            hold(1, 5);
            final UUID hearing = stoppedAtSecondAttendance();
            final JdbcReconcileStore capFive = new JdbcReconcileStore(jdbc,
                    ReconcileConfiguration.moveTransactions(transactionManager), reconcile.giveUpBudget(),
                    pipeline.eventWait(), reconcile.verificationPeriod(), pipeline.idleLimit(),
                    pipeline.writeReserve(), fence, pipelineObserver, 5);
            final UnconfirmedRow read = candidate(hearing);

            final boolean resumed = underLease(lease -> capFive.resume(lease, read,
                    new RowDecision.Resume(Step.ATTENDANCE_SENT)));

            assertThat(resumed).as("resumed, with no slot").isTrue();
            assertThat(row(hearing)).containsEntry(RESUMED, true).containsEntry(SLOT, null)
                    .containsEntry("held_slot", null);
            assertThat(slotsHeld()).as("slots 1 to 5 only").isEqualTo(5);
            PipelineInvariants.check(jdbc, 5);
        }

        @Test
        @DisplayName("The lowest free slot locked by another transaction (004's claim): skipped, the next taken at once")
        void a_free_slot_locked_by_another_transaction_should_be_skipped_without_waiting() throws Exception {
            final UUID hearing = stoppedAtSecondAttendance();
            final UnconfirmedRow read = candidate(hearing);
            final RunLease lease = shortLock(Duration.ofSeconds(30)).acquire().orElseThrow();
            try (ExecutorService worker = Executors.newSingleThreadExecutor();
                 SessionLock claim = new SessionLock(SessionLock.SLOT_LOCK, 1)) {
                final Future<Boolean> resumed = worker.submit(() -> store.resume(lease, read,
                        new RowDecision.Resume(Step.ATTENDANCE_SENT)));

                assertThat(resumed.get(10, TimeUnit.SECONDS)).as("resumed at once, not waiting on slot 1").isTrue();
                assertThat(row(hearing).get(SLOT)).as("slot 2, on the row").isEqualTo(2);
                assertThat(row(hearing).get("held_slot")).as("and on the slot").isEqualTo(2);
                assertThat(slotFree(1)).as("slot 1 left free").isTrue();
                claim.close();
            } finally {
                jdbc.sql("DELETE FROM bulk_job_lock").update();
            }
        }
    }

    // ---------------------------------------------------------------- the store's compare-and-set

    @Nested
    @DisplayName("Each write is one compare-and-set; a lost one takes no slot")
    class CompareAndSet {

        private final RowDecision.Resume attendance = new RowDecision.Resume(Step.ATTENDANCE_SENT);

        private boolean resume(final UnconfirmedRow read) {
            return underLease(lease -> store.resume(lease, read, attendance));
        }

        private void change(final UUID hearing, final String set) {
            jdbc.sql("UPDATE bulk_resulting_hearing SET " + set + " WHERE hearing_id = :h").param("h", hearing)
                    .update();
        }

        /** Nothing written: the row as it was, at its version, and no slot taken. */
        private void unchanged(final UUID hearing, final boolean written) {
            assertThat(written).as("lost").isFalse();
            assertThat(row(hearing)).containsEntry(STATUS, STILL_UNCONFIRMED).containsEntry(RESUMED, false)
                    .containsEntry(SLOT, null).containsEntry("held_slot", null);
            assertThat(slotsHeld()).as("the slot taking rolled back").isZero();
        }

        @Test
        @DisplayName("A row changed since it was read (its row version): the resume and the save resend are lost")
        void a_row_changed_since_it_was_read_should_lose_both_writes() {
            final UUID past = stoppedAtSecondAttendance();
            final UUID atSave = stoppedAtSave();
            final UnconfirmedRow pastRead = candidate(past);
            final UnconfirmedRow saveRead = candidate(atSave);
            change(past, "row_version = row_version + 1");
            change(atSave, "row_version = row_version + 1");

            unchanged(past, resume(pastRead));
            unchanged(atSave, underLease(lease -> store.resendSave(lease, saveRead)));
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"CONFLICT_PENDING", "ALL_TARGETS_SHARED_PENDING"})
        @DisplayName("Parked since it was read, its version kept: lost")
        void a_row_parked_since_it_was_read_should_lose(final String park) {
            final UUID hearing = stoppedAtSecondAttendance();
            final UnconfirmedRow read = candidate(hearing);
            change(hearing, "failure_code = '" + park + "'");

            unchanged(hearing, resume(read));
        }

        @Test
        @DisplayName("Resumed since it was read, its version kept: lost")
        void a_row_resumed_since_it_was_read_should_lose() {
            final UUID hearing = stoppedAtSecondAttendance();
            final UnconfirmedRow read = candidate(hearing);
            change(hearing, "resumed_at = now() - interval '1 minute'");

            final boolean written = resume(read);

            assertThat(written).isFalse();
            assertThat(row(hearing)).containsEntry(STATUS, STILL_UNCONFIRMED).containsEntry("attempt", 1);
            assertThat(slotsHeld()).isZero();
        }

        @Test
        @DisplayName("Under a live claim, its version kept: lost")
        void a_row_under_a_live_claim_should_lose() {
            final UUID hearing = stoppedAtSecondAttendance();
            final UnconfirmedRow read = candidate(hearing);
            change(hearing, "claim_owner = 'another', claim_token = gen_random_uuid(), "
                    + "claim_deadline_at = now() + interval '1 minute', claim_expires_at = now() + interval '2 minutes'");

            unchanged(hearing, resume(read));
            change(hearing, "claim_owner = NULL, claim_token = NULL, claim_deadline_at = NULL, claim_expires_at = NULL");
        }

        @Test
        @DisplayName("Under a claim that has expired: resumed, and the claim's owner, token, expiry and deadline cleared")
        void a_row_under_an_expired_claim_should_be_resumed_with_its_claim_cleared() {
            final UUID hearing = stoppedAtSecondAttendance();
            change(hearing, "claim_owner = 'stopped-worker', claim_token = gen_random_uuid(), "
                    + "claim_deadline_at = now() - interval '2 seconds', claim_expires_at = now() - interval '1 second'");

            assertThat(resume(candidate(hearing))).as("an expired claim holds nothing back").isTrue();

            assertThat(row(hearing)).containsEntry(STATUS, IN_PROGRESS).containsEntry(RESUMED, true)
                    .containsEntry("claim_owner", null).containsEntry("claim_token", null)
                    .containsEntry("claim_expires_at", null).containsEntry("claim_deadline_at", null);
        }

        @Test
        @DisplayName("Back within its settle delay, its version kept (a park's L): lost")
        void a_row_within_its_settle_delay_should_lose() {
            final UUID hearing = stoppedAtSecondAttendance();
            final UnconfirmedRow read = candidate(hearing);
            change(hearing, "last_unconfirmed_at = now()");

            unchanged(hearing, resume(read));
        }

        @Test
        @DisplayName("Its budget ended by the time of the change: lost")
        void a_row_whose_budget_has_ended_should_lose() {
            final UUID hearing = stoppedAtSecondAttendance();
            final UnconfirmedRow read = candidate(hearing);
            change(hearing, "first_unconfirmed_at = now() - interval '30 minutes' - interval '1 second'");

            unchanged(hearing, resume(read));
        }

        @Test
        @DisplayName("No longer UNCONFIRMED, its version kept: lost")
        void a_row_no_longer_unconfirmed_should_lose() {
            final UUID hearing = stoppedAtSecondAttendance();
            final UnconfirmedRow read = candidate(hearing);
            change(hearing, "status = 'IN_PROGRESS'");

            final boolean written = resume(read);

            assertThat(written).isFalse();
            assertThat(row(hearing)).containsEntry(STATUS, IN_PROGRESS).containsEntry(RESUMED, false)
                    .containsEntry(SLOT, null);
            assertThat(slotsHeld()).isZero();
            change(hearing, "status = 'UNCONFIRMED'");
        }

        @Test
        @DisplayName("A save resend of a row no longer at its save, its version kept: lost")
        void a_save_resend_of_a_row_no_longer_at_its_save_should_lose() {
            final UUID hearing = stoppedAtSave();
            final UnconfirmedRow read = candidate(hearing);
            change(hearing, "step = 'DRAFT_SAVED'");

            unchanged(hearing, underLease(lease -> store.resendSave(lease, read)));
        }

        @Test
        @DisplayName("005's record no longer naming the batch at the version by the time of the change: lost")
        void a_record_changed_since_the_read_should_lose() {
            final UUID hearing = stoppedAtSecondAttendance();
            final UnconfirmedRow read = candidate(hearing);
            assertThat(read.ownedAtNextVersion()).as("read as owned").isTrue();
            jdbc.sql("UPDATE bulk_draft_owner SET bulk_id = :b WHERE hearing_id = :h").param("b", OTHER_BULK)
                    .param("h", hearing).update();

            unchanged(hearing, resume(read));
        }

        @Test
        @DisplayName("A resume of a row read with no version read: lost, 005's record not taken as naming the batch")
        void a_resume_of_a_row_read_with_no_version_read_should_lose() {
            final UUID hearing = stoppedAtSecondAttendance();
            final UnconfirmedRow r = candidate(hearing);
            assertThat(r.ownedAtNextVersion()).as("read as owned").isTrue();
            final UnconfirmedRow noVersionRead = new UnconfirmedRow(r.bulkId(), r.batchRef(), r.hearingId(),
                    r.rowVersion(), r.step(), r.attempt(), null, r.targetOffenceIds(), r.confirmedDefendantIds(),
                    r.shareSent(), r.commandCorrelationId(), r.park(), r.failureDetail(), r.resumedAt(),
                    r.firstUnconfirmedAt(), r.lastUnconfirmedAt(), r.createdBy(), r.hearingDate(),
                    r.templateLineCount(), r.ownedAtNextVersion(), r.settleDelayPassed(), r.budgetEnded(),
                    r.deadlinePassed());

            unchanged(hearing, resume(noVersionRead));
        }

        @Test
        @DisplayName("A save resend of a row with no version read: lost, as no save could be sent at the next version")
        void a_save_resend_of_a_row_with_no_version_read_should_lose() {
            final UUID hearing = stoppedAtSave();
            change(hearing, "version_read = NULL");
            final UnconfirmedRow read = candidate(hearing);
            assertThat(read.versionRead()).as("read with no version").isNull();

            unchanged(hearing, underLease(lease -> store.resendSave(lease, read)));
        }

        @Test
        @DisplayName("A resume written takes the lowest free slot, both sides, and the next takes the next slot")
        void each_resume_should_take_the_lowest_free_slot() {
            final UUID first = stoppedAtSecondAttendance();
            final UUID second = stoppedAtSecondAttendance();
            final UnconfirmedRow firstRead = candidate(first);
            final UnconfirmedRow secondRead = candidate(second);

            assertThat(resume(firstRead)).isTrue();
            assertThat(resume(secondRead)).isTrue();

            assertThat(row(first).get("held_slot")).isEqualTo(1).isEqualTo(row(first).get(SLOT));
            assertThat(row(second).get("held_slot")).isEqualTo(2).isEqualTo(row(second).get(SLOT));
        }
    }

    // ---------------------------------------------------------------- per-statement bounds

    @Nested
    @DisplayName("Each statement of a resume has only what is left before the run's cutoff (004 plan, Transaction bounds)")
    class Bounds {

        @Test
        @DisplayName("A resume that waited on its row has only what is left for 005's record: cut off at the cutoff,"
                + " nothing written and no slot taken")
        void a_resume_that_waited_on_its_row_should_have_only_what_is_left_for_the_record() throws Exception {
            final UUID hearing = stoppedAtSecondAttendance();
            final UnconfirmedRow read = candidate(hearing);
            final RunLease lease = shortLock(Duration.ofSeconds(10)).acquire().orElseThrow();
            final OffsetDateTime cutoff = OffsetDateTime.ofInstant(lease.cutoff(), ZoneOffset.UTC);
            final boolean endedByTheCutoff;
            try (ExecutorService worker = Executors.newSingleThreadExecutor();
                 SessionLock rowHolder = new SessionLock(SessionLock.ROW_LOCK, hearing);
                 SessionLock recordHolder = new SessionLock(SessionLock.RECORD_LOCK, hearing)) {
                final Future<Boolean> resumed = worker.submit(() -> store.resume(lease, read,
                        new RowDecision.Resume(Step.ATTENDANCE_SENT)));
                awaitAWaitOn("bulk_resulting_hearing", "FOR UPDATE");
                // The row held until 5 s before the cutoff: without each statement's own allowance, the record's
                // wait would be given the fence's whole first allowance again (about 8 s), ending 3 s past it.
                await().atMost(AT_MOST).until(() -> jdbc.sql(
                                "SELECT clock_timestamp() >= CAST(:c AS timestamptz) - interval '5 seconds'")
                        .param("c", cutoff).query(Boolean.class).single());
                rowHolder.close();
                awaitAWaitOn("bulk_draft_owner", "FOR SHARE");

                assertThatThrownBy(() -> resumed.get(AT_MOST.toSeconds(), TimeUnit.SECONDS))
                        .as("cut off by the lock_timeout reset before the record's read")
                        .isInstanceOf(ExecutionException.class)
                        .cause().isExactlyInstanceOf(RunCutOffException.class)
                        .hasMessage("Reconcile change cut off: TIMED_OUT");
                endedByTheCutoff = jdbc.sql(
                                "SELECT clock_timestamp() < CAST(:c AS timestamptz) + interval '1500 milliseconds'")
                        .param("c", cutoff).query(Boolean.class).single();
                recordHolder.close();
            } finally {
                jdbc.sql("DELETE FROM bulk_job_lock").update();
            }

            assertThat(endedByTheCutoff).as("the record's wait ended by the cutoff, not 5 s before it plus the"
                    + " fence's first allowance").isTrue();
            assertThat(row(hearing)).containsEntry(STATUS, STILL_UNCONFIRMED).containsEntry(RESUMED, false)
                    .containsEntry("attempt", 1).containsEntry(SLOT, null).containsEntry("held_slot", null);
            assertThat(slotsHeld()).as("no slot taken").isZero();
            assertThat(owners()).as("005's record as it was").isEqualTo(1);
        }
    }

    /** A lock with a short lease, its cutoff 2 s before the lease ends. */
    private JdbcRunLock shortLock(final Duration lockAtMostFor) {
        return new JdbcRunLock(jdbc, lockAtMostFor, Duration.ofMillis(1), Duration.ofSeconds(2), "resume-it",
                System::nanoTime);
    }

    private boolean slotFree(final int slot) {
        return jdbc.sql("SELECT hearing_id IS NULL FROM bulk_inflight WHERE token_id = :s").param("s", slot)
                .query(Boolean.class).single();
    }

    /** Waits until another session waits on a lock in its locking read of the table. */
    private void awaitAWaitOn(final String table, final String lock) {
        await().atMost(AT_MOST).until(() -> jdbc.sql("""
                        SELECT count(*) FROM pg_stat_activity
                        WHERE pid <> pg_backend_pid() AND wait_event_type = 'Lock'
                          AND query LIKE '%FROM ' || :table || '%' || :lock || '%'""")
                .param("table", table).param("lock", lock).query(Integer.class).single() == 1);
    }

    /** Holds one lock in a session of its own, so that a resume started meanwhile meets it. */
    private final class SessionLock implements AutoCloseable {

        private static final String SLOT_LOCK = "SELECT 1 FROM bulk_inflight WHERE token_id = ? FOR UPDATE";
        private static final String ROW_LOCK = "SELECT 1 FROM bulk_resulting_hearing WHERE hearing_id = ? FOR UPDATE";
        private static final String RECORD_LOCK = "SELECT 1 FROM bulk_draft_owner WHERE hearing_id = ? FOR UPDATE";

        private final Connection connection;

        SessionLock(final String lock, final Object key) throws SQLException {
            connection = dataSource.getConnection();
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(lock)) {
                statement.setObject(1, key);
                try (ResultSet locked = statement.executeQuery()) {
                    if (!locked.next()) {
                        throw new IllegalStateException("The test's own lock was not taken");
                    }
                }
            }
        }

        /** Rolls back and closes the session, releasing its lock; a second close does nothing. */
        @Override
        public void close() throws SQLException {
            if (!connection.isClosed()) {
                connection.rollback();
                connection.close();
            }
        }
    }
}

package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D1;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D2;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.USER;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.attendanceId;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.shareId;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.support.DefaultRulePoller;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 004 User Story 2 through the poller, the row store and hearing's attendance command (WireMock),
 * with dispatch {@code unguarded} and 005's confirmations written by the row contract. Every fixture
 * is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.pipeline.dispatch=unguarded", "bulkresulting.pipeline.poll-interval=1h"})
class AttendanceIT {

    private static final String COMMAND = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final String CONTENT_TYPE = "application/vnd.hearing.update-defendant-attendance-on-hearing-day+json";
    private static final String HEARING_QUERY = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String SHARE_COMMAND = COMMAND + "/[0-9a-f-]+/2026-12-01";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PipelinePoller poller;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private HearingRows rows;

    @Autowired
    private DataSource dataSource;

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
        WIREMOCK.stubFor(post(urlPathEqualTo(COMMAND)).willReturn(aResponse().withStatus(202)));
        WIREMOCK.stubFor(post(urlPathMatching(SHARE_COMMAND)).willReturn(aResponse().withStatus(202)));
        PipelineRows.clear(jdbc);
    }

    private static List<LoggedRequest> attendanceCalls() {
        return WIREMOCK.findAll(postRequestedFor(urlPathEqualTo(COMMAND)));
    }

    private static String body(final UUID hearingId, final UUID defendant, final String attendance) {
        return """
                {"hearingId": "%s", "defendantId": "%s", "attendanceDay": {"day": "2026-12-01", "attendanceType": "%s"}}"""
                .formatted(hearingId, defendant, attendance);
    }

    @Nested
    @DisplayName("One defendant at a time (scenarios 1 and 4)")
    class OneAtATime {

        @Test
        void each_defendant_once_in_order_then_the_share() {
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "DRAFT_SAVED", "");

            poller.poll();

            assertThat(attendanceCalls()).hasSize(1);
            WIREMOCK.verify(postRequestedFor(urlPathEqualTo(COMMAND))
                    .withHeader("Content-Type", equalTo(CONTENT_TYPE))
                    .withHeader("CJSCPPUID", equalTo(USER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(attendanceId(hearing, D1)))
                    .withHeader("Content-Length", equalTo(String.valueOf(attendanceCalls().getFirst().getBody().length)))
                    .withRequestBody(equalToJson(body(hearing, D1, "NOT_PRESENT"))));
            final Map<String, Object> sent = PipelineRows.read(jdbc, hearing);
            assertThat(sent).containsEntry("status", "IN_PROGRESS").containsEntry("step", "ATTENDANCE_SENT")
                    .containsEntry("pending", D1.toString()).containsEntry("command_correlation_id",
                            attendanceId(hearing, D1)).containsEntry("unclaimed", true).containsEntry("due", false)
                    .containsEntry("attempts", 0).containsEntry("started", true);
            assertThat(sent.get("inflight_slot")).isNotNull();

            poller.poll();
            assertThat(attendanceCalls()).as("not sent again before its outcome").hasSize(1);

            PipelineRows.confirm(jdbc, hearing, D1);
            poller.poll();
            assertThat(attendanceCalls()).hasSize(2);
            WIREMOCK.verify(postRequestedFor(urlPathEqualTo(COMMAND))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(attendanceId(hearing, D2)))
                    .withRequestBody(equalToJson(body(hearing, D2, "NOT_PRESENT"))));

            PipelineRows.confirm(jdbc, hearing, D2);
            poller.poll();
            assertThat(attendanceCalls()).as("D1 under the second case is not sent again").hasSize(2);
            assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(SHARE_COMMAND)))).as("then the share")
                    .hasSize(1);
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS")
                    .containsEntry("step", "SHARE_SENT").containsEntry("command_correlation_id", shareId(hearing))
                    .containsEntry("confirmed", D1 + "," + D2).containsEntry("due", false)
                    .containsEntry("unclaimed", true);
            assertThat(PipelineRows.read(jdbc, hearing).get("inflight_slot")).as("slot held for the share").isNotNull();
        }

        @Test
        void the_batchs_attendance_should_be_sent_whatever_is_recorded() {
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "BY_VIDEO");
            PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "DRAFT_SAVED", "");

            poller.poll();

            WIREMOCK.verify(postRequestedFor(urlPathEqualTo(COMMAND))
                    .withRequestBody(equalToJson(body(hearing, D1, "BY_VIDEO"))));
        }
    }

    @Nested
    @DisplayName("The batch's attendance replaces whatever is recorded (FR-029, CRA-401)")
    class ExistingAttendance {

        @Test
        void an_explicit_selection_should_be_sent_to_every_defendant_whatever_is_recorded() {
            final UUID hearing = UUID.randomUUID();
            stubExistingAttendance(hearing, "NOT_PRESENT");
            PipelineRows.batch(jdbc, "IN_PERSON");
            PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "DRAFT_SAVED", "");

            poller.poll();
            PipelineRows.confirm(jdbc, hearing, D1);
            poller.poll();

            assertThat(attendanceCalls()).hasSize(2);
            WIREMOCK.verify(postRequestedFor(urlPathEqualTo(COMMAND))
                    .withRequestBody(equalToJson(body(hearing, D1, "IN_PERSON"))));
            WIREMOCK.verify(postRequestedFor(urlPathEqualTo(COMMAND))
                    .withRequestBody(equalToJson(body(hearing, D2, "IN_PERSON"))));
            assertNoHearingRecordRead(hearing);
        }

        @Test
        void a_mixed_batch_should_send_the_batchs_attendance_to_hearings_with_and_without_existing_attendance() {
            final UUID withExisting = UUID.randomUUID();
            final UUID withNone = UUID.randomUUID();
            final List<UUID> hearings = List.of(withExisting, withNone);
            stubExistingAttendance(withExisting, "IN_PERSON");
            PipelineRows.batch(jdbc, "BY_VIDEO");
            PipelineRows.row(jdbc, withExisting, "IN_PROGRESS", "DRAFT_SAVED", "");
            PipelineRows.row(jdbc, withNone, "IN_PROGRESS", "DRAFT_SAVED", "");

            for (final UUID defendant : List.of(D1, D2)) {
                poller.poll();
                for (final UUID hearing : hearings) {
                    assertThat(PipelineRows.read(jdbc, hearing)).as("awaiting %s", defendant)
                            .containsEntry("pending", defendant.toString());
                    PipelineRows.confirm(jdbc, hearing, defendant);
                }
            }
            poller.poll();

            assertThat(attendanceCalls()).hasSize(4);
            for (final UUID hearing : hearings) {
                for (final UUID defendant : List.of(D1, D2)) {
                    WIREMOCK.verify(1, postRequestedFor(urlPathEqualTo(COMMAND))
                            .withRequestBody(equalToJson(body(hearing, defendant, "BY_VIDEO"))));
                }
                assertThat(PipelineRows.read(jdbc, hearing)).as("both shared alike")
                        .containsEntry("status", "IN_PROGRESS").containsEntry("confirmed", D1 + "," + D2)
                        .containsEntry("step", "SHARE_SENT").containsEntry("share_ids", shareId(hearing));
                assertNoHearingRecordRead(hearing);
            }
        }

        /**
         * The attendance step takes its defendants from the stored read targets (FR-019), so it
         * makes no {@code get.hearing} call; reads in other steps are allowed (FR-016) and not checked here.
         */
        private static void assertNoHearingRecordRead(final UUID hearingId) {
            WIREMOCK.verify(0, getRequestedFor(urlPathEqualTo(HEARING_QUERY + hearingId)));
        }

        /**
         * Stubs hearing's record with an attendance already recorded for both defendants on the
         * hearing day (synthetic). The field shape is illustrative, not taken from hearing's contract,
         * and nothing here parses it: the batch's attendance is sent whatever is recorded.
         */
        private static void stubExistingAttendance(final UUID hearingId, final String attendance) {
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_QUERY + hearingId)).willReturn(okJson("""
                    {"hearing": {"id": "%1$s", "defendantAttendance": [
                      {"defendantId": "%2$s", "attendanceDays": [{"day": "%5$s", "attendanceType": "%4$s"}]},
                      {"defendantId": "%3$s", "attendanceDays": [{"day": "%5$s", "attendanceType": "%4$s"}]}]}}"""
                    .formatted(hearingId, D1, D2, attendance, PipelineRows.DAY))));
        }
    }

    @Nested
    @DisplayName("No attendance on a save not confirmed (scenario 3)")
    class NotConfirmed {

        @Test
        void a_row_before_its_save_is_confirmed_or_parked_should_never_be_sent_attendance() {
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            PipelineRows.row(jdbc, UUID.randomUUID(), "IN_PROGRESS", "DRAFT_SENT", "");
            PipelineRows.row(jdbc, UUID.randomUUID(), "UNCONFIRMED", "DRAFT_SENT", "failure_code = 'CONFLICT_PENDING'");
            PipelineRows.row(jdbc, UUID.randomUUID(), "PENDING", null, "");

            poller.poll();
            poller.poll();

            assertThat(attendanceCalls()).isEmpty();
        }
    }

    @Nested
    @DisplayName("Call results (FR-034)")
    class CallResults {

        @Test
        void refused_should_be_not_eligible_and_free_the_slot_and_roll_the_batch_up() {
            WIREMOCK.stubFor(post(urlPathEqualTo(COMMAND)).willReturn(aResponse().withStatus(403)));
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "DRAFT_SAVED", "");

            poller.poll();

            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "NOT_ELIGIBLE")
                    .containsEntry("failure_code", "NOT_PERMITTED")
                    .containsEntry("failure_detail", "step=att;dependency=hearing;status=403")
                    .containsEntry("not_due", true).containsEntry("unclaimed", true);
            assertThat(PipelineRows.read(jdbc, hearing).get("inflight_slot")).isNull();
            assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                    .single()).isZero();
            assertThat(jdbc.sql("SELECT status || ':' || failed_count || ':' || done_count FROM bulk_resulting "
                    + "WHERE bulk_id = :b").param("b", BULK).query(String.class).single()).isEqualTo("FAILED:1:0");
        }

        @Test
        void rejected_should_be_technical_failure() {
            WIREMOCK.stubFor(post(urlPathEqualTo(COMMAND)).willReturn(aResponse().withStatus(400)));
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "DRAFT_SAVED", "");

            poller.poll();

            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "TECHNICAL_FAILURE")
                    .containsEntry("failure_code", "REQUEST_REJECTED");
        }

        @Test
        void a_5xx_should_be_uncertain_and_wait_as_if_accepted() {
            WIREMOCK.stubFor(post(urlPathEqualTo(COMMAND)).willReturn(aResponse().withStatus(503)));
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "DRAFT_SAVED", "");

            poller.poll();
            poller.poll();

            assertThat(attendanceCalls()).hasSize(1);
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS")
                    .containsEntry("step", "ATTENDANCE_SENT").containsEntry("pending", D1.toString())
                    .containsEntry("unclaimed", true);
        }
    }

    @Nested
    @DisplayName("Not sent, retries and the budget against the store (FR-034a, FR-035)")
    class NotSent {

        @Test
        void a_try_shown_not_sent_should_roll_back_keep_the_id_and_slot_and_back_off() {
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "DRAFT_SAVED", "");
            final PipelineRow claimed = rows.claim("test", 1, Set.of()).getFirst();
            final int version = rows.recordAttendanceSent(claimed, attendanceId(hearing, D1), D1, Duration.ofSeconds(60))
                    .orElseThrow();

            assertThat(rows.rollBackNotSent(claimed, version, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=att;dependency=hearing;failure=connection-refused")).isTrue();

            final Map<String, Object> rolledBack = PipelineRows.read(jdbc, hearing);
            assertThat(rolledBack).containsEntry("step", "DRAFT_SAVED").containsEntry("attempts", 1)
                    .containsEntry("command_correlation_id", attendanceId(hearing, D1)).containsEntry("started", true)
                    .containsEntry("failure_detail", "step=att;dependency=hearing;failure=connection-refused")
                    .containsEntry("unclaimed", true).containsEntry("due", false);
            assertThat(rolledBack.get("pending")).isNull();
            assertThat(rolledBack.get("inflight_slot")).isEqualTo(claimed.inflightSlot());
            assertThat(jdbc.sql("SELECT next_attempt_at BETWEEN now() + interval '4 seconds' AND now() + interval "
                    + "'6 seconds' FROM bulk_resulting_hearing WHERE hearing_id = :h").param("h", hearing)
                    .query(Boolean.class).single()).isTrue();
            assertThat(rows.release(claimed, version)).as("the claim is gone: a later write loses").isFalse();
        }

        @Test
        void a_retry_due_with_the_budget_spent_should_fail_with_no_call() {
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "DRAFT_SAVED", "attempts = 3, command_correlation_id = '"
                    + attendanceId(hearing, D1) + "', step_started_at = now() - interval '16 minutes'");

            poller.poll();

            assertThat(attendanceCalls()).isEmpty();
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "TECHNICAL_FAILURE")
                    .containsEntry("failure_code", "DEPENDENCY_UNAVAILABLE");
        }

        @Test
        void a_refusal_of_one_hearing_should_leave_the_others_unchanged() {
            final UUID refused = UUID.randomUUID();
            final UUID other = UUID.randomUUID();
            WIREMOCK.stubFor(post(urlPathEqualTo(COMMAND)).withRequestBody(matchingJsonPath("$.hearingId",
                    equalTo(refused.toString()))).willReturn(aResponse().withStatus(401)));
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            PipelineRows.row(jdbc, refused, "IN_PROGRESS", "DRAFT_SAVED", "");
            PipelineRows.row(jdbc, other, "IN_PROGRESS", "DRAFT_SAVED", "");

            poller.poll();

            assertThat(PipelineRows.read(jdbc, refused)).containsEntry("status", "NOT_ELIGIBLE")
                    .containsEntry("failure_code", "NOT_PERMITTED");
            assertThat(PipelineRows.read(jdbc, other)).containsEntry("status", "IN_PROGRESS")
                    .containsEntry("step", "ATTENDANCE_SENT").containsEntry("pending", D1.toString());
            assertThat(jdbc.sql("SELECT status FROM bulk_resulting WHERE bulk_id = :b").param("b", BULK)
                    .query(String.class).single()).as("one row still open").isEqualTo("IN_PROGRESS");
        }
    }

    @Nested
    @DisplayName("A resumed attempt's ownership (scenario 5; FR-028, the decided ownership rule)")
    class ResumedAttempt {

        private static final UUID OTHER_BATCH = UUID.fromString("b0000000-0000-4000-8000-000000000099");
        private static final String SAVE_TYPE = "application/vnd.hearing.save-draft-result-v2+json";

        /** The version 006's resumed row read (L): the saved version is L + 1. */
        private static final int VERSION_READ = 3;

        private static String id(final UUID hearingId, final String command) {
            return BULK + ":" + hearingId + ":" + PipelineRows.DAY + ":2:" + command;
        }

        /**
         * A row 006 resumed as attempt 2 at the step where it stopped, as 006 writes it (row contract):
         * IN_PROGRESS, no command id, no defendant awaited, the confirmed defendants kept, no budget
         * running, due now, unclaimed, holding no slot.
         */
        private void resumed(final UUID hearingId, final String step, final UUID... confirmed) {
            PipelineRows.row(jdbc, hearingId, "IN_PROGRESS", step, "");
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing
                               SET attempt = 2, version_read = :v, recheck_passed_at = now(),
                                   confirmed_defendant_ids = :confirmed
                             WHERE hearing_id = :h""")
                    .param("v", VERSION_READ).param("confirmed", confirmed).param("h", hearingId).update();
        }

        private void holdSlot(final UUID hearingId) {
            jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = 1")
                    .param("b", BULK).param("h", hearingId).update();
            jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = 1 WHERE hearing_id = :h")
                    .param("h", hearingId).update();
        }

        private void owner(final UUID hearingId, final UUID bulkId, final int versionWritten) {
            jdbc.sql("""
                            INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
                            VALUES (:h, DATE '2026-12-01', :v, :b)""")
                    .param("h", hearingId).param("v", versionWritten).param("b", bulkId).update();
        }

        private String ownerOf(final UUID hearingId) {
            return jdbc.sql("""
                            SELECT bulk_id || ':' || version_written FROM bulk_draft_owner
                            WHERE hearing_id = :h AND hearing_day = DATE '2026-12-01'""")
                    .param("h", hearingId).query(String.class).optional().orElse("none");
        }

        private List<LoggedRequest> shares() {
            return WIREMOCK.findAll(postRequestedFor(urlPathMatching(SHARE_COMMAND)));
        }

        @ParameterizedTest
        @ValueSource(strings = {"DRAFT_SAVED", "ATTENDANCE_SENT"})
        void a_record_naming_this_batch_at_the_saved_version_should_send_attendance_to_the_defendant_not_confirmed_only(
                final String step) {
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            resumed(hearing, step, D1);
            owner(hearing, BULK, VERSION_READ + 1);

            poller.poll();

            assertThat(attendanceCalls()).hasSize(1);
            WIREMOCK.verify(postRequestedFor(urlPathEqualTo(COMMAND))
                    .withHeader("CJSCPPUID", equalTo(USER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(id(hearing, "att:" + D2)))
                    .withRequestBody(equalToJson(body(hearing, D2, "NOT_PRESENT"))));
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS")
                    .containsEntry("step", "ATTENDANCE_SENT").containsEntry("pending", D2.toString())
                    .containsEntry("confirmed", D1.toString())
                    .containsEntry("command_correlation_id", id(hearing, "att:" + D2));
            assertThat(ownerOf(hearing)).as("nothing written to the record").isEqualTo(BULK + ":" + (VERSION_READ + 1));
            assertThat(shares()).isEmpty();
        }

        @Test
        void the_share_should_follow_as_usual_and_the_record_is_checked_before_the_first_command_only() {
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            resumed(hearing, "DRAFT_SAVED", D1);
            owner(hearing, BULK, VERSION_READ + 1);
            poller.poll();
            jdbc.sql("DELETE FROM bulk_draft_owner WHERE hearing_id = :h").param("h", hearing).update();

            PipelineRows.confirm(jdbc, hearing, D2);
            poller.poll();

            assertThat(attendanceCalls()).hasSize(1);
            assertThat(shares()).hasSize(1);
            WIREMOCK.verify(postRequestedFor(urlPathMatching(SHARE_COMMAND))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(id(hearing, "share"))));
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS")
                    .containsEntry("step", "SHARE_SENT").containsEntry("confirmed", D1 + "," + D2);
        }

        @Test
        void both_defendants_confirmed_should_send_only_the_share() {
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            resumed(hearing, "ATTENDANCE_SENT", D1, D2);
            owner(hearing, BULK, VERSION_READ + 1);

            poller.poll();

            assertThat(attendanceCalls()).isEmpty();
            assertThat(shares()).hasSize(1);
            WIREMOCK.verify(postRequestedFor(urlPathMatching(SHARE_COMMAND))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(id(hearing, "share"))));
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("step", "SHARE_SENT")
                    .containsEntry("command_correlation_id", id(hearing, "share"));
        }

        @ParameterizedTest(name = "{0}: {1}")
        @CsvSource({
            "DRAFT_SAVED, none",
            "DRAFT_SAVED, another batch",
            "DRAFT_SAVED, the version read",
            "DRAFT_SAVED, a later version",
            "ATTENDANCE_SENT, none",
            "ATTENDANCE_SENT, another batch",
            "DRAFT_SAVED, no version read"
        })
        void a_record_not_naming_this_batch_at_the_saved_version_should_be_draft_in_progress_with_nothing_sent(
                final String step, final String ownerRecord) {
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            resumed(hearing, step, D1);
            holdSlot(hearing);
            switch (ownerRecord) {
                case "another batch" -> owner(hearing, OTHER_BATCH, VERSION_READ + 1);
                case "the version read" -> owner(hearing, BULK, VERSION_READ);
                case "a later version" -> owner(hearing, BULK, VERSION_READ + 2);
                case "no version read" -> {
                    owner(hearing, BULK, VERSION_READ + 1);
                    jdbc.sql("UPDATE bulk_resulting_hearing SET version_read = NULL WHERE hearing_id = :h")
                            .param("h", hearing).update();
                }
                default -> {
                    // No record.
                }
            }
            final String before = ownerOf(hearing);

            poller.poll();
            poller.poll();

            assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(COMMAND + ".*")))).as("nothing sent")
                    .isEmpty();
            final Map<String, Object> moved = PipelineRows.read(jdbc, hearing);
            assertThat(moved).containsEntry("status", "DRAFT_IN_PROGRESS").containsEntry("step", step)
                    .containsEntry("confirmed", D1.toString()).containsEntry("unclaimed", true)
                    .containsEntry("not_due", true);
            assertThat(moved.get("failure_code")).isNull();
            assertThat(moved.get("command_correlation_id")).isNull();
            assertThat(moved.get("inflight_slot")).as("slot released").isNull();
            assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                    .single()).isZero();
            assertThat(jdbc.sql("SELECT status || ':' || failed_count || ':' || done_count FROM bulk_resulting "
                    + "WHERE bulk_id = :b").param("b", BULK).query(String.class).single()).as("rolled up")
                    .isEqualTo("FAILED:1:0");
            assertThat(ownerOf(hearing)).as("nothing written to the record").isEqualTo(before);
        }

        @Test
        void a_resumed_row_holding_no_slot_and_not_shown_as_the_batchs_should_be_draft_in_progress_with_no_slot_taken() {
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            resumed(hearing, "DRAFT_SAVED", D1);

            poller.poll();
            poller.poll();

            assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(COMMAND + ".*")))).as("nothing sent")
                    .isEmpty();
            final Map<String, Object> moved = PipelineRows.read(jdbc, hearing);
            assertThat(moved).containsEntry("status", "DRAFT_IN_PROGRESS").containsEntry("step", "DRAFT_SAVED")
                    .containsEntry("confirmed", D1.toString()).containsEntry("unclaimed", true)
                    .containsEntry("not_due", true);
            assertThat(moved.get("failure_code")).isNull();
            assertThat(moved.get("inflight_slot")).as("no slot taken").isNull();
            assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                    .single()).as("no slot taken").isZero();
            assertThat(jdbc.sql("SELECT status || ':' || failed_count || ':' || done_count FROM bulk_resulting "
                    + "WHERE bulk_id = :b").param("b", BULK).query(String.class).single()).as("rolled up")
                    .isEqualTo("FAILED:1:0");
            assertThat(ownerOf(hearing)).as("nothing written to the record").isEqualTo("none");
        }

        /**
         * The check's exclusion of a defendant awaited: seeded with no command id, so only the awaited
         * defendant keeps the row out of the check.
         */
        @Test
        void a_resumed_row_awaiting_a_defendant_should_not_be_checked_and_should_wait_as_usual() {
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            resumed(hearing, "ATTENDANCE_SENT", D1);
            jdbc.sql("UPDATE bulk_resulting_hearing SET pending_defendant_id = :d WHERE hearing_id = :h")
                    .param("d", D2).param("h", hearing).update();

            DefaultRulePoller.of(context).poll();

            assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(COMMAND + ".*")))).as("nothing sent")
                    .isEmpty();
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS")
                    .containsEntry("step", "ATTENDANCE_SENT").containsEntry("pending", D2.toString())
                    .containsEntry("confirmed", D1.toString()).containsEntry("due", false)
                    .containsEntry("unclaimed", true);
            assertThat(ownerOf(hearing)).as("no record, none written").isEqualTo("none");
        }

        @ParameterizedTest
        @ValueSource(strings = {
            "SELECT bulk_id FROM bulk_resulting FOR SHARE",
            "SELECT token_id FROM bulk_inflight WHERE token_id = 1 FOR UPDATE"
        })
        void a_busy_batch_or_slot_should_leave_the_row_as_it_was_for_a_later_poll(final String lock) throws SQLException {
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            resumed(hearing, "DRAFT_SAVED", D1);
            holdSlot(hearing);
            final Map<String, Object> before = PipelineRows.read(jdbc, hearing);

            try (Connection other = dataSource.getConnection()) {
                other.setAutoCommit(false);
                try (Statement statement = other.createStatement()) {
                    statement.execute(lock);
                    poller.poll();
                } finally {
                    other.rollback();
                }
            }

            assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(COMMAND + ".*")))).isEmpty();
            assertThat(PipelineRows.read(jdbc, hearing)).as("nothing written").isEqualTo(before);

            poller.poll();

            assertThat(PipelineRows.read(jdbc, hearing)).as("moved once the lock is gone")
                    .containsEntry("status", "DRAFT_IN_PROGRESS");
        }

        @Test
        void a_save_resend_at_read_should_not_be_checked_and_should_save_at_the_version_after_the_version_read() {
            WIREMOCK.stubFor(get(urlPathEqualTo(PipelineRows.DEFINITIONS_PATH))
                    .willReturn(okJson(PipelineRows.DEFINITIONS)));
            final UUID hearing = UUID.randomUUID();
            PipelineRows.batch(jdbc, "NOT_PRESENT");
            resumed(hearing, "READ");

            poller.poll();

            final List<LoggedRequest> saves = WIREMOCK.findAll(postRequestedFor(urlPathMatching(SHARE_COMMAND))
                    .withHeader("Content-Type", equalTo(SAVE_TYPE)));
            assertThat(saves).hasSize(1);
            assertThat(saves.getFirst().getHeader("CPPCLIENTCORRELATIONID")).isEqualTo(id(hearing, "save"));
            assertThat(saves.getFirst().getBodyAsString()).contains("\"version\":" + (VERSION_READ + 1));
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS")
                    .containsEntry("step", "DRAFT_SENT").containsEntry("command_correlation_id", id(hearing, "save"));
            assertThat(ownerOf(hearing)).as("no record, none written").isEqualTo("none");
        }
    }

    @Test
    void an_expired_wait_with_004s_rule_should_wait_again_with_no_call() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.batch(jdbc, "NOT_PRESENT");
        PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "ATTENDANCE_SENT",
                "pending_defendant_id = '" + D1 + "', command_correlation_id = '" + attendanceId(hearing, D1) + "'");

        DefaultRulePoller.of(context).poll();

        assertThat(attendanceCalls()).isEmpty();
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS").containsEntry("due", false)
                .containsEntry("unclaimed", true);
    }
}

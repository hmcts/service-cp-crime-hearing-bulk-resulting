package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D1;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D2;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.attendanceId;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.github.tomakehurst.wiremock.WireMockServer;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.TextMessage;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import uk.gov.hmcts.cp.bulkresulting.config.OutcomeEventsConfiguration;
import uk.gov.hmcts.cp.bulkresulting.events.jms.HearingOutcomeListener;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.OutcomeSource;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchSnapshot;
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchState;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 005's attendance confirmation through an embedded Artemis broker: the shared durable subscription,
 * the intake, the kept event and the applier, then 004's next run. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.events.enabled=true", "spring.artemis.mode=embedded",
    "bulkresulting.events.sweep-interval=1h", "bulkresulting.pipeline.dispatch=unguarded",
    "bulkresulting.pipeline.poll-interval=1h"})
class OutcomeEventsIT {

    private static final String ATTENDANCE = "public.hearing.defendant-attendance-updated";
    private static final String SAVED = "public.hearing.draft-result-saved";
    private static final String MANAGE = "public.hearing.manage-results-failed";
    private static final String SHARE_FAILED = "public.hearing.share-results-failed";
    private static final String VALIDATION = "public.hearing.results-validation-failed";
    private static final String SUCCESS = "public.events.hearing.hearing-resulted-success";
    private static final String COMMAND = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final Duration PATIENCE = Duration.ofSeconds(10);
    private static final UUID OTHER_BULK = UUID.fromString("b0000000-0000-4000-8000-000000000002");
    private static final UUID OTHER_USER = UUID.fromString("77777777-7777-4777-8777-777777777778");
    private static final LocalDate HEARING_DATE = LocalDate.of(2026, 12, 1);
    private static final int SLOT = 3;

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));

    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private ConnectionFactory connectionFactory;
    @Autowired
    private OutcomeSource outcomeSource;
    @Autowired
    private OutcomeEventsConfiguration.ScheduledSweep sweep;
    @Autowired
    private PipelinePoller poller;
    @Autowired
    private HearingRows rows;
    @Autowired
    private BatchState batchState;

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
        PipelineRows.clear(jdbc);
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
        PipelineRows.batch(jdbc, "NOT_PRESENT");
    }

    private void publish(final UUID eventId, final String name, final String correlation, final String payload) {
        final JmsTemplate jms = new JmsTemplate(connectionFactory);
        jms.setPubSubDomain(true);
        jms.send(HearingOutcomeListener.DESTINATION, session -> {
            final TextMessage message = session.createTextMessage("""
                    {"_metadata": {"id": "%s", "name": "%s", "correlation": {"client": "%s"}}%s}"""
                    .formatted(eventId, name, correlation, payload));
            message.setStringProperty("CPPNAME", name);
            return message;
        });
    }

    private static String attendancePayload(final UUID hearing, final String defendant) {
        return ", \"hearingId\": \"%s\", \"defendantId\": \"%s\", \"attendanceDay\": {\"day\": \"2026-12-01\"}"
                .formatted(hearing, defendant);
    }

    private static String savedPayload(final UUID hearing) {
        return ", \"hearingId\": \"%s\"".formatted(hearing);
    }

    private List<Map<String, Object>> owner(final UUID hearing) {
        return jdbc.sql("""
                        SELECT version_written, bulk_id FROM bulk_draft_owner
                        WHERE hearing_id = :h AND hearing_day = DATE '2026-12-01'""")
                .param("h", hearing).query().listOfRows();
    }

    private Map<String, Object> kept(final UUID eventId) {
        return jdbc.sql("""
                        SELECT state, reason, step, defendant_id::text AS defendant, error_type, error_code
                        FROM bulk_event_inbox WHERE event_id = :e""")
                .param("e", eventId).query().singleRow();
    }

    private int failureCount(final UUID eventId) {
        return jdbc.sql("SELECT failure_count FROM bulk_event_inbox WHERE event_id = :e").param("e", eventId)
                .query(Integer.class).single();
    }

    private int keptCount() {
        return jdbc.sql("SELECT count(*) FROM bulk_event_inbox").query(Integer.class).single();
    }

    private void waitingOn(final UUID hearing, final UUID defendant, final String confirmed) {
        PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "ATTENDANCE_SENT", "pending_defendant_id = '" + defendant
                + "', command_correlation_id = '" + attendanceId(hearing, defendant) + "', confirmed_defendant_ids = '"
                + confirmed + "', next_attempt_at = now() + interval '1 minute', attempts = 2, step_started_at = now()");
    }

    /** A later batch, as 003 writes it, by the given user. */
    private void laterBatch(final UUID bulkId, final UUID createdBy) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode, created_at)
                        SELECT :b, :u, 'hash-2', court_centre_id, hearing_day, hearing_date, template,
                               attendance_type, court_clerk, 'IN_PROGRESS', 1, 'enforce',
                               created_at + interval '1 second'
                        FROM bulk_resulting WHERE bulk_id = :first""")
                .param("b", bulkId).param("u", createdBy).param("first", PipelineRows.BULK).update();
    }

    private void otherRow(final UUID bulkId, final UUID hearing, final String status) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt,
                                                            next_attempt_at, failure_code)
                        VALUES (:b, :h, :s, 'READ', 1, now() + interval '1 hour',
                                CASE WHEN :s = 'NOT_ELIGIBLE' THEN 'HEARING_LOCKED' END)""")
                .param("b", bulkId).param("h", hearing).param("s", status).update();
    }

    private void holdSlot(final UUID bulkId, final UUID hearing, final int slot) {
        jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :s")
                .param("b", bulkId).param("h", hearing).param("s", slot).update();
        jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :s WHERE bulk_id = :b AND hearing_id = :h")
                .param("s", slot).param("b", bulkId).param("h", hearing).update();
    }

    private Map<String, Object> batch(final UUID bulkId) {
        return jdbc.sql("""
                        SELECT status, hearing_count, done_count, failed_count FROM bulk_resulting
                        WHERE bulk_id = :b""").param("b", bulkId).query().singleRow();
    }

    private BatchSnapshot search(final UUID hearing) {
        return batchState.snapshot(Set.of(hearing), HEARING_DATE, PipelineRows.USER);
    }

    @Test
    void the_subscription_should_be_the_active_outcome_source() {
        await().atMost(PATIENCE).until(outcomeSource::active);
    }

    @Test
    void the_awaited_attendance_should_confirm_the_defendant_and_the_next_run_should_send_the_next() {
        final UUID hearing = UUID.randomUUID();
        waitingOn(hearing, D1, "{}");
        jdbc.sql("UPDATE bulk_resulting_hearing SET claim_owner = 'w', claim_token = gen_random_uuid(), "
                + "claim_expires_at = now() + interval '2 minutes', claim_deadline_at = now() + interval '90 seconds'")
                .update();
        final UUID eventId = UUID.randomUUID();

        publish(eventId, ATTENDANCE, attendanceId(hearing, D1), attendancePayload(hearing, D1.toString()));

        await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(eventId).get("state")));
        assertThat(kept(eventId)).containsEntry("reason", "CHANGED").containsEntry("step", "att")
                .containsEntry("defendant", D1.toString());
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS")
                .containsEntry("step", "ATTENDANCE_SENT").containsEntry("confirmed", D1.toString())
                .containsEntry("unclaimed", true).containsEntry("due", true).containsEntry("attempts", 0)
                .containsEntry("started", false).containsEntry("command_correlation_id", attendanceId(hearing, D1));
        assertThat(PipelineRows.read(jdbc, hearing).get("pending")).isNull();

        poller.poll();

        WIREMOCK.verify(postRequestedFor(urlPathEqualTo(COMMAND))
                .withHeader("CPPCLIENTCORRELATIONID", equalTo(attendanceId(hearing, D2))));
    }

    @Test
    void a_redelivery_should_change_nothing() {
        final UUID hearing = UUID.randomUUID();
        waitingOn(hearing, D1, "{}");
        final UUID eventId = UUID.randomUUID();
        publish(eventId, ATTENDANCE, attendanceId(hearing, D1), attendancePayload(hearing, D1.toString()));
        await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(eventId).get("state")));
        final Object version = PipelineRows.read(jdbc, hearing).get("row_version");

        publish(eventId, ATTENDANCE, attendanceId(hearing, D1), attendancePayload(hearing, D1.toString()));
        final UUID second = UUID.randomUUID();
        publish(second, ATTENDANCE, attendanceId(hearing, D1), attendancePayload(hearing, D1.toString()));

        await().atMost(PATIENCE).until(() -> keptCount() == 2 && "APPLIED".equals(kept(second).get("state")));
        assertThat(kept(second)).containsEntry("reason", "ROW_MOVED_ON");
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("row_version", version)
                .containsEntry("confirmed", D1.toString());
    }

    @Test
    void foreign_malformed_and_mismatched_events_should_be_dropped_or_kept_in_error() {
        final UUID hearing = UUID.randomUUID();
        waitingOn(hearing, D1, "{}");
        final UUID malformed = UUID.randomUUID();
        final UUID mismatched = UUID.randomUUID();
        final UUID otherBatch = UUID.randomUUID();

        publish(UUID.randomUUID(), ATTENDANCE, "ui-session-1", attendancePayload(hearing, D1.toString()));
        publish(otherBatch, ATTENDANCE, attendanceId(UUID.randomUUID(), D1), attendancePayload(hearing,
                D1.toString()));
        publish(malformed, ATTENDANCE, attendanceId(hearing, D1), attendancePayload(hearing, "not-a-uuid"));
        publish(mismatched, ATTENDANCE, attendanceId(hearing, D1), attendancePayload(hearing, D2.toString()));

        await().atMost(PATIENCE).until(() -> keptCount() == 2);
        assertThat(kept(malformed)).containsEntry("state", "ERROR").containsEntry("reason", "MALFORMED_PAYLOAD");
        assertThat(kept(mismatched)).containsEntry("state", "ERROR").containsEntry("reason", "PAYLOAD_MISMATCH");
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("pending", D1.toString())
                .containsEntry("confirmed", "");
    }

    @Test
    void an_answer_for_a_defendant_bulk_never_read_should_be_applied_as_not_an_answer_with_the_row_unchanged() {
        final UUID hearing = UUID.randomUUID();
        waitingOn(hearing, D1, "{}");
        final Map<String, Object> before = PipelineRows.read(jdbc, hearing);
        final UUID notRead = UUID.randomUUID();
        final UUID stray = UUID.randomUUID();

        publish(stray, ATTENDANCE, attendanceId(hearing, notRead), attendancePayload(hearing, notRead.toString()));

        await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(stray).get("state")));
        assertThat(kept(stray)).containsEntry("reason", "NOT_AN_ANSWER");
        assertThat(failureCount(stray)).isZero();
        assertThat(PipelineRows.read(jdbc, hearing)).isEqualTo(before);
    }

    @Test
    void an_answer_before_its_command_is_recorded_should_wait_then_apply_on_the_sweep() {
        final UUID hearing = UUID.randomUUID();
        waitingOn(hearing, D1, "{}");
        final UUID early = UUID.randomUUID();

        publish(early, ATTENDANCE, attendanceId(hearing, D2), attendancePayload(hearing, D2.toString()));
        await().atMost(PATIENCE).until(() -> keptCount() == 1 && "AWAITING_COMMAND".equals(kept(early).get("reason")));
        assertThat(kept(early)).containsEntry("state", "RECEIVED");

        PipelineRows.confirm(jdbc, hearing, D1);
        jdbc.sql("UPDATE bulk_resulting_hearing SET pending_defendant_id = :d, command_correlation_id = :id")
                .param("d", D2).param("id", attendanceId(hearing, D2)).update();
        jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now()").update();
        sweep.run();

        assertThat(kept(early)).containsEntry("state", "APPLIED").containsEntry("reason", "CHANGED");
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("confirmed", D1 + "," + D2);
    }

    @Test
    void a_saves_late_draft_saved_after_the_row_moved_on_should_record_ownership_only_never_counted_as_failed() {
        final UUID hearing = UUID.randomUUID();
        waitingOn(hearing, D1, "{}");
        final Object version = PipelineRows.read(jdbc, hearing).get("row_version");
        final UUID saved = UUID.randomUUID();

        publish(saved, SAVED, PipelineRows.saveId(hearing), savedPayload(hearing));

        await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(saved).get("state")));
        assertThat(kept(saved)).containsEntry("reason", "ROW_MOVED_ON");
        assertThat(jdbc.sql("SELECT failure_count FROM bulk_event_inbox WHERE event_id = :e").param("e", saved)
                .query(Integer.class).single()).isZero();
        assertThat(owner(hearing)).containsExactly(Map.of("version_written", 1, "bulk_id", PipelineRows.BULK));
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("row_version", version)
                .containsEntry("step", "ATTENDANCE_SENT");
    }

    @Test
    void a_share_success_should_make_the_row_success_never_counted_as_failed() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "SHARE_SENT", "command_correlation_id = '"
                + PipelineRows.shareId(hearing) + "', share_correlation_ids = ARRAY['" + PipelineRows.shareId(hearing)
                + "'], next_attempt_at = now() + interval '1 minute'");
        final int version = (Integer) PipelineRows.read(jdbc, hearing).get("row_version");
        final UUID success = UUID.randomUUID();

        publish(success, SUCCESS, PipelineRows.shareId(hearing), savedPayload(hearing));

        await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(success).get("state")));
        assertThat(kept(success)).containsEntry("reason", "CHANGED");
        assertThat(jdbc.sql("SELECT failure_count FROM bulk_event_inbox WHERE event_id = :e").param("e", success)
                .query(Integer.class).single()).isZero();
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("row_version", version + 1)
                .containsEntry("status", "SUCCESS").containsEntry("step", "SHARE_SENT");
        assertThat(jdbc.sql("""
                        SELECT h.shared_by, h.shared_at = k.received_at AS at_receipt
                        FROM bulk_resulting_hearing h JOIN bulk_event_inbox k ON k.event_id = :e
                        WHERE h.hearing_id = :h""").param("e", success).param("h", hearing).query().singleRow())
                .as("the submitter shared it, when bulk received the success")
                .containsEntry("shared_by", PipelineRows.USER).containsEntry("at_receipt", true);
    }

    @Test
    void an_expired_wait_unconfirmed_row_should_be_confirmed_back_to_in_progress_keeping_its_first_time() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "UNCONFIRMED", "ATTENDANCE_SENT", "pending_defendant_id = '" + D1
                + "', command_correlation_id = '" + attendanceId(hearing, D1)
                + "', first_unconfirmed_at = TIMESTAMPTZ '2026-12-01 10:00:00+00'");
        final UUID eventId = UUID.randomUUID();

        publish(eventId, ATTENDANCE, attendanceId(hearing, D1), attendancePayload(hearing, D1.toString()));

        await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(eventId).get("state")));
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS")
                .containsEntry("confirmed", D1.toString()).containsEntry("due", true);
        assertThat(PipelineRows.read(jdbc, hearing).get("inflight_slot")).isNull();
        assertThat(jdbc.sql("SELECT first_unconfirmed_at = TIMESTAMPTZ '2026-12-01 10:00:00+00' FROM "
                + "bulk_resulting_hearing WHERE hearing_id = :h").param("h", hearing).query(Boolean.class).single())
                .isTrue();
    }

    @Test
    void an_answer_for_a_final_or_parked_row_should_change_nothing() {
        final UUID finalRow = UUID.randomUUID();
        final UUID parked = UUID.randomUUID();
        PipelineRows.row(jdbc, finalRow, "NOT_ELIGIBLE", "ATTENDANCE_SENT", "pending_defendant_id = '" + D1
                + "', command_correlation_id = '" + attendanceId(finalRow, D1) + "', failure_code = 'NOT_PERMITTED'");
        PipelineRows.row(jdbc, parked, "UNCONFIRMED", "ATTENDANCE_SENT", "pending_defendant_id = '" + D1
                + "', command_correlation_id = '" + attendanceId(parked, D1) + "', failure_code = 'CONFLICT_PENDING'");
        final UUID toFinal = UUID.randomUUID();
        final UUID toParked = UUID.randomUUID();

        publish(toFinal, ATTENDANCE, attendanceId(finalRow, D1), attendancePayload(finalRow, D1.toString()));
        publish(toParked, ATTENDANCE, attendanceId(parked, D1), attendancePayload(parked, D1.toString()));

        await().atMost(PATIENCE).until(() -> keptCount() == 2 && "APPLIED".equals(kept(toFinal).get("state"))
                && "APPLIED".equals(kept(toParked).get("state")));
        assertThat(kept(toFinal)).containsEntry("reason", "ROW_FINAL");
        assertThat(kept(toParked)).containsEntry("reason", "ROW_PARKED");
        assertThat(PipelineRows.read(jdbc, finalRow)).containsEntry("confirmed", "").containsEntry("status", "NOT_ELIGIBLE");
        assertThat(PipelineRows.read(jdbc, parked)).containsEntry("confirmed", "").containsEntry("status", "UNCONFIRMED");
    }

    @Test
    void intake_should_log_no_correlation_id_or_user_id() {
        final UUID hearing = UUID.randomUUID();
        waitingOn(hearing, D1, "{}");
        final UUID malformed = UUID.randomUUID();

        final List<String> lines = CapturedLogs.during(() -> {
            publish(malformed, ATTENDANCE, attendanceId(hearing, D1), attendancePayload(hearing, "not-a-uuid"));
            await().atMost(PATIENCE).until(() -> keptCount() == 1);
            return null;
        });

        assertThat(lines).anyMatch(line -> line.contains("MALFORMED_PAYLOAD"))
                .noneMatch(line -> line.contains(attendanceId(hearing, D1)) || line.contains(PipelineRows.USER.toString())
                        || line.contains("not-a-uuid"));
    }

    @Test
    void an_event_for_a_refused_batch_or_another_day_should_be_dropped() {
        final UUID hearing = UUID.randomUUID();
        waitingOn(hearing, D1, "{}");
        final UUID refusedHearing = UUID.randomUUID();
        laterBatch(OTHER_BULK, OTHER_USER);
        otherRow(OTHER_BULK, refusedHearing, "IN_PROGRESS");
        jdbc.sql("UPDATE bulk_resulting SET status = 'REFUSED' WHERE bulk_id = :b").param("b", OTHER_BULK).update();
        final UUID forAnotherDay = UUID.randomUUID();
        final UUID forTheRefusedBatch = UUID.randomUUID();
        final UUID marker = UUID.randomUUID();

        publish(forAnotherDay, ATTENDANCE, PipelineRows.BULK + ":" + hearing + ":2026-12-02:1:att:" + D1,
                ", \"hearingId\": \"" + hearing + "\", \"defendantId\": \"" + D1 + "\"");
        publish(forTheRefusedBatch, ATTENDANCE, OTHER_BULK + ":" + refusedHearing + ":" + PipelineRows.DAY + ":1:att:"
                + D1, attendancePayload(refusedHearing, D1.toString()));
        // The marker goes through the same listener after both, on the batch that is never changed.
        publish(marker, ATTENDANCE, attendanceId(hearing, D1), attendancePayload(hearing, D1.toString()));

        await().atMost(PATIENCE).until(() -> keptCount() >= 1 && jdbc.sql(
                "SELECT count(*) FROM bulk_event_inbox WHERE event_id = :e AND state = 'APPLIED'")
                .param("e", marker).query(Integer.class).single() == 1);
        assertThat(jdbc.sql("SELECT event_id FROM bulk_event_inbox").query(UUID.class).list())
                .as("only the marker kept").containsExactly(marker)
                .doesNotContain(forAnotherDay, forTheRefusedBatch);
    }

    /** A row waiting on its save, as 004 records it at the save's (b). */
    private void waitingOnSave(final UUID hearing, final String status, final String extra) {
        PipelineRows.row(jdbc, hearing, status, "DRAFT_SENT", "command_correlation_id = '" + PipelineRows.saveId(hearing)
                + "', version_read = 3, attempts = 2, step_started_at = now() - interval '20 seconds', "
                + "failure_detail = 'step=save', next_attempt_at = now() + interval '1 minute'");
        if (!extra.isEmpty()) {
            jdbc.sql("UPDATE bulk_resulting_hearing SET " + extra + " WHERE hearing_id = :h").param("h", hearing)
                    .update();
        }
    }

    @Nested
    @DisplayName("A confirmed save (US3 sc 1, 3, 4 and 6; FR-013, FR-014)")
    class SaveConfirmed {

        @Test
        void the_draft_saved_should_confirm_the_save_record_ownership_and_the_next_run_should_send_attendance() {
            final UUID hearing = UUID.randomUUID();
            waitingOnSave(hearing, "IN_PROGRESS", "claim_owner = 'w', claim_token = gen_random_uuid(), "
                    + "claim_expires_at = now() + interval '2 minutes', claim_deadline_at = now() + interval '90 seconds'");
            final UUID eventId = UUID.randomUUID();

            publish(eventId, SAVED, PipelineRows.saveId(hearing), savedPayload(hearing));

            await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(eventId).get("state")));
            assertThat(kept(eventId)).containsEntry("reason", "CHANGED").containsEntry("step", "save");
            final Map<String, Object> row = PipelineRows.read(jdbc, hearing);
            assertThat(row).containsEntry("status", "IN_PROGRESS").containsEntry("step", "DRAFT_SAVED")
                    .containsEntry("unclaimed", true).containsEntry("due", true).containsEntry("attempts", 0)
                    .containsEntry("started", false).containsEntry("command_correlation_id", PipelineRows.saveId(hearing));
            assertThat(row.get("failure_detail")).isNull();
            assertThat(owner(hearing)).containsExactly(Map.of("version_written", 4, "bulk_id", PipelineRows.BULK));

            poller.poll();

            WIREMOCK.verify(postRequestedFor(urlPathEqualTo(COMMAND))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(attendanceId(hearing, D1))));
        }

        @Test
        void an_ownership_record_with_a_higher_version_should_never_be_replaced_and_a_lower_one_should() {
            final UUID higher = UUID.randomUUID();
            final UUID lower = UUID.randomUUID();
            final UUID otherBatch = UUID.randomUUID();
            waitingOnSave(higher, "IN_PROGRESS", "");
            waitingOnSave(lower, "IN_PROGRESS", "");
            jdbc.sql("""
                            INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
                            VALUES (:h, DATE '2026-12-01', 9, :o), (:l, DATE '2026-12-01', 2, :o)""")
                    .param("h", higher).param("l", lower).param("o", otherBatch).update();
            final UUID toHigher = UUID.randomUUID();
            final UUID toLower = UUID.randomUUID();

            publish(toHigher, SAVED, PipelineRows.saveId(higher), savedPayload(higher));
            publish(toLower, SAVED, PipelineRows.saveId(lower), savedPayload(lower));

            await().atMost(PATIENCE).until(() -> keptCount() == 2 && "APPLIED".equals(kept(toHigher).get("state"))
                    && "APPLIED".equals(kept(toLower).get("state")));
            assertThat(PipelineRows.read(jdbc, higher)).containsEntry("step", "DRAFT_SAVED");
            assertThat(owner(higher)).containsExactly(Map.of("version_written", 9, "bulk_id", otherBatch));
            assertThat(owner(lower)).containsExactly(Map.of("version_written", 4, "bulk_id", PipelineRows.BULK));
        }

        @Test
        void a_workers_write_at_the_version_it_claimed_made_after_the_confirmation_should_change_nothing() {
            final UUID hearing = UUID.randomUUID();
            PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "READ", "version_read = 3");
            final PipelineRow claimed = rows.claim("worker", 1, Set.of()).getFirst();
            final int version = rows.recordSaveSent(claimed, PipelineRows.saveId(hearing), Duration.ofSeconds(60))
                    .orElseThrow();
            final UUID eventId = UUID.randomUUID();

            publish(eventId, SAVED, PipelineRows.saveId(hearing), savedPayload(hearing));

            await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(eventId).get("state")));
            final Map<String, Object> confirmed = PipelineRows.read(jdbc, hearing);
            assertThat(confirmed).containsEntry("step", "DRAFT_SAVED").containsEntry("unclaimed", true);
            assertThat(rows.mayStillSend(claimed, version, false, Duration.ofSeconds(1))).isFalse();
            assertThat(rows.release(claimed, version)).isFalse();
            assertThat(PipelineRows.read(jdbc, hearing)).isEqualTo(confirmed);
        }

        @Test
        void an_expired_wait_unconfirmed_row_should_go_back_in_progress_with_no_slot_keeping_its_first_time() {
            final UUID hearing = UUID.randomUUID();
            waitingOnSave(hearing, "UNCONFIRMED", "next_attempt_at = NULL, "
                    + "first_unconfirmed_at = TIMESTAMPTZ '2026-12-01 10:00:00+00', last_unconfirmed_at = now()");
            final UUID eventId = UUID.randomUUID();

            publish(eventId, SAVED, PipelineRows.saveId(hearing), savedPayload(hearing));

            await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(eventId).get("state")));
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS")
                    .containsEntry("step", "DRAFT_SAVED").containsEntry("due", true);
            assertThat(PipelineRows.read(jdbc, hearing).get("inflight_slot")).isNull();
            assertThat(jdbc.sql("SELECT first_unconfirmed_at = TIMESTAMPTZ '2026-12-01 10:00:00+00' FROM "
                    + "bulk_resulting_hearing WHERE hearing_id = :h").param("h", hearing).query(Boolean.class).single())
                    .isTrue();
            assertThat(owner(hearing)).hasSize(1);
        }

        @Test
        void a_late_draft_saved_on_a_row_given_up_as_not_shared_should_record_ownership_and_leave_the_row() {
            final UUID hearing = UUID.randomUUID();
            waitingOnSave(hearing, "NOT_SHARED", "next_attempt_at = NULL");
            final Object version = PipelineRows.read(jdbc, hearing).get("row_version");
            final UUID eventId = UUID.randomUUID();

            publish(eventId, SAVED, PipelineRows.saveId(hearing), savedPayload(hearing));

            await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(eventId).get("state")));
            assertThat(kept(eventId)).containsEntry("reason", "ROW_FINAL");
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "NOT_SHARED")
                    .containsEntry("row_version", version);
            assertThat(owner(hearing)).containsExactly(Map.of("version_written", 4, "bulk_id", PipelineRows.BULK));
        }

        @Test
        void an_early_draft_saved_should_wait_then_be_applied_once_the_save_is_recorded() {
            final UUID hearing = UUID.randomUUID();
            PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "READ", "version_read = 3");
            final UUID early = UUID.randomUUID();

            publish(early, SAVED, PipelineRows.saveId(hearing), savedPayload(hearing));
            await().atMost(PATIENCE).until(() -> keptCount() == 1
                    && "AWAITING_COMMAND".equals(kept(early).get("reason")));
            assertThat(failureCount(early)).isZero();
            assertThat(owner(hearing)).isEmpty();

            jdbc.sql("UPDATE bulk_resulting_hearing SET step = 'DRAFT_SENT', command_correlation_id = :id")
                    .param("id", PipelineRows.saveId(hearing)).update();
            jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now()").update();
            sweep.run();

            assertThat(kept(early)).containsEntry("state", "APPLIED").containsEntry("reason", "CHANGED");
            assertThat(failureCount(early)).isZero();
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("step", "DRAFT_SAVED");
            assertThat(owner(hearing)).hasSize(1);
        }

        @Test
        void a_draft_saved_or_save_rejection_before_the_first_read_should_wait_with_no_failure_counted() {
            final UUID hearing = UUID.randomUUID();
            PipelineRows.row(jdbc, hearing, "IN_PROGRESS", null, "");
            final UUID saved = UUID.randomUUID();
            final UUID refused = UUID.randomUUID();

            publish(saved, SAVED, PipelineRows.saveId(hearing), savedPayload(hearing));
            publish(refused, MANAGE, PipelineRows.saveId(hearing), (", \"hearingId\": \"%s\", \"error\": {\"type\": "
                    + "\"VERSION\", \"code\": \"101\"}, \"info\": {\"hearingDay\": \"2026-12-01\"}").formatted(hearing));
            await().atMost(PATIENCE).until(() -> keptCount() == 2
                    && "AWAITING_COMMAND".equals(kept(saved).get("reason"))
                    && "AWAITING_COMMAND".equals(kept(refused).get("reason")));

            assertThat(kept(saved)).containsEntry("state", "RECEIVED");
            assertThat(kept(refused)).containsEntry("state", "RECEIVED");
            assertThat(failureCount(saved)).isZero();
            assertThat(failureCount(refused)).isZero();
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("step", null)
                    .containsEntry("status", "IN_PROGRESS");
            assertThat(owner(hearing)).isEmpty();

            jdbc.sql("UPDATE bulk_resulting_hearing SET step = 'DRAFT_SENT', command_correlation_id = :id, "
                    + "version_read = 3 WHERE hearing_id = :h").param("id", PipelineRows.saveId(hearing))
                    .param("h", hearing).update();
            jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now()").update();
            sweep.run();

            assertThat(kept(saved)).containsEntry("state", "APPLIED");
            assertThat(kept(refused)).containsEntry("state", "APPLIED");
            assertThat(failureCount(saved)).isZero();
            assertThat(failureCount(refused)).isZero();
            assertThat(owner(hearing)).containsExactly(Map.of("version_written", 4, "bulk_id", PipelineRows.BULK));
        }

        @Test
        void a_draft_saved_carrying_a_malformed_defendant_id_should_be_kept_and_confirm_the_save() {
            final UUID hearing = UUID.randomUUID();
            waitingOnSave(hearing, "IN_PROGRESS", "");
            final UUID eventId = UUID.randomUUID();

            publish(eventId, SAVED, PipelineRows.saveId(hearing), ", \"hearingId\": \"%s\", \"defendantId\": \"not-a-uuid\""
                    .formatted(hearing));

            await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(eventId).get("state")));
            assertThat(kept(eventId)).containsEntry("reason", "CHANGED");
            assertThat(jdbc.sql("SELECT payload_defendant_id IS NULL FROM bulk_event_inbox WHERE event_id = :e")
                    .param("e", eventId).query(Boolean.class).single()).isTrue();
        }

        @Test
        void an_earlier_attempts_late_draft_saved_should_confirm_the_resent_save_and_record_ownership() {
            final UUID hearing = UUID.randomUUID();
            final String attemptTwoSave = PipelineRows.BULK + ":" + hearing + ":" + PipelineRows.DAY + ":2:save";
            waitingOnSave(hearing, "IN_PROGRESS", "attempt = 2, command_correlation_id = '" + attemptTwoSave + "'");
            final UUID eventId = UUID.randomUUID();

            publish(eventId, SAVED, PipelineRows.saveId(hearing), savedPayload(hearing));

            await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(eventId).get("state")));
            assertThat(kept(eventId)).containsEntry("reason", "CHANGED");
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS")
                    .containsEntry("step", "DRAFT_SAVED").containsEntry("due", true)
                    .containsEntry("command_correlation_id", attemptTwoSave);
            assertThat(owner(hearing)).containsExactly(Map.of("version_written", 4, "bulk_id", PipelineRows.BULK));
        }

        @Test
        void an_earlier_attempts_late_draft_saved_should_confirm_a_resent_save_parked_on_a_version_conflict() {
            final UUID hearing = UUID.randomUUID();
            final String attemptTwoSave = PipelineRows.BULK + ":" + hearing + ":" + PipelineRows.DAY + ":2:save";
            waitingOnSave(hearing, "UNCONFIRMED", "attempt = 2, command_correlation_id = '" + attemptTwoSave
                    + "', failure_code = 'CONFLICT_PENDING'");
            final UUID eventId = UUID.randomUUID();

            publish(eventId, SAVED, PipelineRows.saveId(hearing), savedPayload(hearing));

            await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(eventId).get("state")));
            assertThat(kept(eventId)).containsEntry("reason", "CHANGED");
            final Map<String, Object> row = PipelineRows.read(jdbc, hearing);
            assertThat(row).containsEntry("status", "IN_PROGRESS").containsEntry("step", "DRAFT_SAVED");
            assertThat(row.get("failure_code")).isNull();
            assertThat(owner(hearing)).containsExactly(Map.of("version_written", 4, "bulk_id", PipelineRows.BULK));
        }

        @Test
        void a_draft_saved_for_a_recorded_save_with_no_version_read_should_be_counted_and_write_nothing() {
            final UUID hearing = UUID.randomUUID();
            waitingOnSave(hearing, "IN_PROGRESS", "version_read = NULL");
            final Map<String, Object> before = PipelineRows.read(jdbc, hearing);
            final UUID eventId = UUID.randomUUID();

            publish(eventId, SAVED, PipelineRows.saveId(hearing), savedPayload(hearing));

            await().atMost(PATIENCE).until(() -> keptCount() == 1 && jdbc.sql(
                            "SELECT failure_count FROM bulk_event_inbox WHERE event_id = :e").param("e", eventId)
                    .query(Integer.class).single() == 1);
            assertThat(kept(eventId).get("state")).isNotEqualTo("APPLIED");
            assertThat(PipelineRows.read(jdbc, hearing)).isEqualTo(before);
            assertThat(owner(hearing)).isEmpty();
        }

        @Test
        void a_failure_in_the_ownership_write_should_roll_back_the_confirmation_and_leave_the_event_received() {
            final UUID hearing = UUID.randomUUID();
            waitingOnSave(hearing, "IN_PROGRESS", "");
            final Map<String, Object> before = PipelineRows.read(jdbc, hearing);
            final UUID eventId = UUID.randomUUID();
            jdbc.sql("ALTER TABLE bulk_draft_owner ADD CONSTRAINT synthetic_owner_failure CHECK (version_written < 0) "
                    + "NOT VALID").update();
            try {
                publish(eventId, SAVED, PipelineRows.saveId(hearing), savedPayload(hearing));

                await().atMost(PATIENCE).until(() -> keptCount() == 1 && jdbc.sql(
                                "SELECT failure_count FROM bulk_event_inbox WHERE event_id = :e").param("e", eventId)
                        .query(Integer.class).single() == 1);
            } finally {
                jdbc.sql("ALTER TABLE bulk_draft_owner DROP CONSTRAINT synthetic_owner_failure").update();
            }
            assertThat(kept(eventId)).containsEntry("state", "RECEIVED");
            assertThat(PipelineRows.read(jdbc, hearing)).as("the row's compare-and-set rolled back").isEqualTo(before);
            assertThat(owner(hearing)).isEmpty();

            jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now()").update();
            sweep.run();

            assertThat(kept(eventId)).containsEntry("state", "APPLIED").containsEntry("reason", "CHANGED");
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("step", "DRAFT_SAVED");
            assertThat(owner(hearing)).containsExactly(Map.of("version_written", 4, "bulk_id", PipelineRows.BULK));
        }

        @Test
        void a_save_whose_draft_saved_never_arrives_should_record_no_ownership_and_stay_hidden() {
            final UUID hearing = UUID.randomUUID();
            waitingOnSave(hearing, "UNCONFIRMED", "next_attempt_at = NULL, first_unconfirmed_at = now(), "
                    + "last_unconfirmed_at = now()");

            sweep.run();

            assertThat(owner(hearing)).isEmpty();
            final BatchSnapshot search = batchState.snapshot(Set.of(hearing), LocalDate.of(2026, 12, 1),
                    PipelineRows.USER);
            assertThat(search.inFlight()).as("hidden as in flight").containsExactly(hearing);
            assertThat(search.versionsWritten()).as("no draft of bulk's own, so any draft hides it").isEmpty();
            assertThat(search.inFlightCount()).isOne();
        }

        @Test
        void the_backlog_of_waiting_draft_saved_events_should_be_applied_by_the_next_sweep_and_carried_on() {
            WIREMOCK.stubFor(post(urlPathMatching(COMMAND + "/[0-9a-f-]+/2026-12-01"))
                    .willReturn(aResponse().withStatus(202)));
            final List<UUID> hearings = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                final UUID hearing = UUID.randomUUID();
                hearings.add(hearing);
                waitingOnSave(hearing, "IN_PROGRESS", "step_started_at = now() - interval '3 days', "
                        + "next_attempt_at = now() + interval '1 hour'");
                jdbc.sql("""
                                INSERT INTO bulk_event_inbox (event_id, event_name, correlation_id, bulk_id, hearing_id,
                                                              hearing_day, attempt, step, payload_hearing_id, reason,
                                                              next_apply_at, received_at)
                                VALUES (gen_random_uuid(), :n, :c, :b, :h, DATE '2026-12-01', 1, 'save', :h,
                                        'RULE_NOT_BUILT', now() - interval '1 second', now() - interval '3 days')""")
                        .param("n", SAVED).param("c", PipelineRows.saveId(hearing)).param("b", PipelineRows.BULK)
                        .param("h", hearing).update();
            }

            sweep.run();

            assertThat(jdbc.sql("SELECT state || ':' || reason || ':' || failure_count FROM bulk_event_inbox")
                    .query(String.class).list()).hasSize(6).containsOnly("APPLIED:CHANGED:0");
            for (final UUID hearing : hearings) {
                assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("step", "DRAFT_SAVED");
                assertThat(owner(hearing)).containsExactly(Map.of("version_written", 4, "bulk_id", PipelineRows.BULK));
            }

            poller.poll();
            confirmAttendances(hearings, D1);
            poller.poll();
            confirmAttendances(hearings, D2);
            poller.poll();

            assertThat(WIREMOCK.findAll(postRequestedFor(urlPathEqualTo(COMMAND)))).hasSize(12);
            assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(COMMAND + "/[0-9a-f-]+/2026-12-01"))))
                    .hasSize(6);
            for (final UUID hearing : hearings) {
                assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("step", "SHARE_SENT")
                        .containsEntry("command_correlation_id", PipelineRows.shareId(hearing));
            }
        }

        private void confirmAttendances(final List<UUID> hearings, final UUID defendant) {
            final List<UUID> events = new ArrayList<>();
            for (final UUID hearing : hearings) {
                final UUID eventId = UUID.randomUUID();
                events.add(eventId);
                publish(eventId, ATTENDANCE, attendanceId(hearing, defendant),
                        attendancePayload(hearing, defendant.toString()));
            }
            await().atMost(PATIENCE).until(() -> events.stream()
                    .allMatch(eventId -> "CHANGED".equals(jdbc.sql("SELECT reason FROM bulk_event_inbox WHERE "
                            + "event_id = :e").param("e", eventId).query(String.class).optional().orElse(null))));
        }
    }

    @Nested
    @DisplayName("Rejections through the broker (SC-001; US2 sc 1 to 5; FR-012, FR-015, FR-019 to FR-024)")
    class Rejections {

        private static final int SIBLING_SLOT = 4;
        private static final int OTHER_BATCH_SLOT = 5;
        private static final String SAVE_STEP = "save";
        private static final String IN_PROGRESS = "IN_PROGRESS";

        /** The row waiting on the step's command, as 004 records it at (b), claimed by a worker, holding a slot. */
        private void waitingOnStep(final UUID hearing, final String step, final String status) {
            final String share = PipelineRows.shareId(hearing);
            if (SAVE_STEP.equals(step)) {
                waitingOnSave(hearing, status, "share_correlation_ids = ARRAY['" + share + "']");
            } else {
                PipelineRows.row(jdbc, hearing, status, "SHARE_SENT", "command_correlation_id = '" + share
                        + "', share_correlation_ids = ARRAY['" + share + "'], confirmed_defendant_ids = '{" + D1
                        + "," + D2 + "}', version_read = 3, attempts = 1, step_started_at = now(), "
                        + "next_attempt_at = now() + interval '1 minute'");
            }
            if (IN_PROGRESS.equals(status)) {
                jdbc.sql("""
                                UPDATE bulk_resulting_hearing
                                   SET claim_owner = 'w', claim_token = gen_random_uuid(),
                                       claim_expires_at = now() + interval '2 minutes',
                                       claim_deadline_at = now() + interval '90 seconds'
                                 WHERE hearing_id = :h""").param("h", hearing).update();
                holdSlot(PipelineRows.BULK, hearing, SLOT);
            }
        }

        private String correlation(final UUID hearing, final String step) {
            return SAVE_STEP.equals(step) ? PipelineRows.saveId(hearing) : PipelineRows.shareId(hearing);
        }

        private String payload(final UUID hearing, final String name, final String type, final String code) {
            return switch (name) {
                case MANAGE -> (", \"hearingId\": \"%s\", \"error\": {\"type\": \"%s\", \"code\": \"%s\", "
                        + "\"reason\": \"Synthetic free text\"}, \"info\": {\"hearingDay\": \"2026-12-01\", "
                        + "\"lastUpdatedVersion\": 3}").formatted(hearing, type, code);
                case VALIDATION -> (", \"hearingId\": \"%s\", \"hearingDay\": \"2026-12-01\", "
                        + "\"rulesEvaluated\": [\"SYN-1\"]").formatted(hearing);
                default -> savedPayload(hearing);
            };
        }

        private Map<String, Object> slots() {
            return jdbc.sql("""
                            SELECT count(*) FILTER (WHERE token_id = 3 AND hearing_id IS NULL) AS slot_freed,
                                   count(*) FILTER (WHERE token_id IN (4, 5) AND hearing_id IS NOT NULL) AS others_held
                            FROM bulk_inflight""").query().singleRow();
        }

        private void applied(final UUID eventId) {
            await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(eventId).get("state")));
            assertThat(kept(eventId)).containsEntry("reason", "CHANGED");
        }

        @ParameterizedTest(name = "{0} {1} {2} {3}")
        @CsvSource({
            "save,  public.hearing.manage-results-failed, STATE, 201, NOT_ELIGIBLE, SAVE_RESULTS_NOT_PERMITTED, '', false",
            "save,  public.hearing.manage-results-failed, STATE, 202, NOT_ELIGIBLE, SHARE_NOT_PERMITTED, '', false",
            "save,  public.hearing.manage-results-failed, STATE, 206, NOT_ELIGIBLE, HEARING_LOCKED, '', false",
            "share, public.hearing.manage-results-failed, STATE, 201, NOT_ELIGIBLE, SAVE_RESULTS_NOT_PERMITTED, '', false",
            "share, public.hearing.manage-results-failed, STATE, 202, NOT_ELIGIBLE, SHARE_NOT_PERMITTED, '', false",
            "share, public.hearing.manage-results-failed, STATE, 206, NOT_ELIGIBLE, HEARING_LOCKED, '', false",
            "save,  public.hearing.manage-results-failed, STATE, 207, TECHNICAL_FAILURE, UNRECOGNISED_HEARING_ERROR, "
                + "';type=STATE;code=207', true",
            "share, public.hearing.manage-results-failed, STATE, 999, TECHNICAL_FAILURE, UNRECOGNISED_HEARING_ERROR, "
                + "';type=STATE;code=999', true",
            "save,  public.hearing.manage-results-failed, STATE, not storable!, TECHNICAL_FAILURE, "
                + "UNRECOGNISED_HEARING_ERROR, ';type=STATE', true",
            "share, public.hearing.share-results-failed, , , NOT_ELIGIBLE, SHARE_RESULTS_FAILED, '', false",
            "share, public.hearing.results-validation-failed, , , VALIDATION_FAILED, RESULTS_VALIDATION_FAILED, '', true"})
        void a_rejection_should_settle_the_row_free_only_its_slot_roll_the_batch_up_and_label_as_search_reads_it(
                final String step, final String name, final String type, final String code, final String status,
                final String failureCode, final String detailTail, final boolean labelled) {
            final UUID hearing = UUID.randomUUID();
            final UUID sibling = UUID.randomUUID();
            final UUID elsewhere = UUID.randomUUID();
            waitingOnStep(hearing, step, "IN_PROGRESS");
            otherRow(PipelineRows.BULK, sibling, "IN_PROGRESS");
            holdSlot(PipelineRows.BULK, sibling, SIBLING_SLOT);
            laterBatch(OTHER_BULK, OTHER_USER);
            otherRow(OTHER_BULK, elsewhere, "IN_PROGRESS");
            holdSlot(OTHER_BULK, elsewhere, OTHER_BATCH_SLOT);
            assertThat(search(hearing).inFlightCount()).isEqualTo(2);
            final UUID eventId = UUID.randomUUID();

            publish(eventId, name, correlation(hearing, step), payload(hearing, name, type, code));

            applied(eventId);
            final String event = name.substring(name.lastIndexOf('.') + 1);
            final Map<String, Object> row = PipelineRows.read(jdbc, hearing);
            assertThat(row).containsEntry("status", status).containsEntry("failure_code", failureCode)
                    .containsEntry("failure_detail", "step=" + step + ";attempt=1;event=" + event + detailTail)
                    .containsEntry("unclaimed", true).containsEntry("not_due", true)
                    .containsEntry("command_correlation_id", correlation(hearing, step))
                    .containsEntry("share_ids", PipelineRows.shareId(hearing));
            assertThat(row.get("inflight_slot")).isNull();
            assertThat(slots()).containsEntry("slot_freed", 1L).containsEntry("others_held", 2L);
            assertThat(batch(PipelineRows.BULK)).containsEntry("status", "IN_PROGRESS").containsEntry("hearing_count", 2)
                    .containsEntry("failed_count", 1);
            final BatchSnapshot search = search(hearing);
            assertThat(search.inFlight()).isEmpty();
            assertThat(search.labelled().contains(hearing)).isEqualTo(labelled);
            assertThat(search.inFlightCount()).as("one lower").isOne();
            assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(".*")))).as("no hearing command").isEmpty();
        }

        @ParameterizedTest
        @CsvSource({"save, 101", "share, 102"})
        void a_version_conflict_should_park_the_row_keeping_its_step_free_its_slot_and_keep_it_hidden_and_counted(
                final String step, final String code) {
            final UUID hearing = UUID.randomUUID();
            waitingOnStep(hearing, step, "IN_PROGRESS");
            final Object stepBefore = PipelineRows.read(jdbc, hearing).get("step");
            final UUID eventId = UUID.randomUUID();

            publish(eventId, MANAGE, correlation(hearing, step), payload(hearing, MANAGE, "VERSION", code));

            applied(eventId);
            final Map<String, Object> row = PipelineRows.read(jdbc, hearing);
            assertThat(row).containsEntry("status", "UNCONFIRMED").containsEntry("failure_code", "CONFLICT_PENDING")
                    .containsEntry("failure_detail", "step=" + step + ";attempt=1;event=manage-results-failed")
                    .containsEntry("step", stepBefore).containsEntry("unclaimed", true).containsEntry("not_due", true)
                    .containsEntry("command_correlation_id", correlation(hearing, step))
                    .containsEntry("share_ids", PipelineRows.shareId(hearing));
            assertThat(row.get("inflight_slot")).isNull();
            assertThat(slots()).containsEntry("slot_freed", 1L);
            assertThat(jdbc.sql("""
                            SELECT first_unconfirmed_at IS NOT NULL AND last_unconfirmed_at IS NOT NULL
                            FROM bulk_resulting_hearing WHERE hearing_id = :h""").param("h", hearing)
                    .query(Boolean.class).single()).isTrue();
            assertThat(batch(PipelineRows.BULK)).containsEntry("status", "IN_PROGRESS").containsEntry("failed_count", 0);
            final BatchSnapshot search = search(hearing);
            assertThat(search.inFlight()).containsExactly(hearing);
            assertThat(search.labelled()).isEmpty();
            assertThat(search.inFlightCount()).isOne();
        }

        @Test
        void a_rejection_of_an_expired_wait_unconfirmed_row_should_settle_it_keeping_its_first_unconfirmed_time() {
            final UUID hearing = UUID.randomUUID();
            waitingOnStep(hearing, "share", "UNCONFIRMED");
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing
                               SET next_attempt_at = NULL, first_unconfirmed_at = TIMESTAMPTZ '2026-12-01 10:00:00+00',
                                   last_unconfirmed_at = TIMESTAMPTZ '2026-12-01 10:00:00+00'
                             WHERE hearing_id = :h""").param("h", hearing).update();
            final UUID eventId = UUID.randomUUID();

            publish(eventId, VALIDATION, PipelineRows.shareId(hearing), payload(hearing, VALIDATION, null, null));

            applied(eventId);
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "VALIDATION_FAILED");
            assertThat(jdbc.sql("SELECT first_unconfirmed_at = TIMESTAMPTZ '2026-12-01 10:00:00+00' FROM "
                    + "bulk_resulting_hearing WHERE hearing_id = :h").param("h", hearing).query(Boolean.class).single())
                    .isTrue();
            assertThat(batch(PipelineRows.BULK)).containsEntry("status", "FAILED").containsEntry("failed_count", 1);
        }

        @Test
        void the_last_open_row_settled_should_roll_the_batch_up_to_failed_in_the_same_change() {
            final UUID hearing = UUID.randomUUID();
            waitingOnStep(hearing, "share", "IN_PROGRESS");
            final UUID eventId = UUID.randomUUID();

            publish(eventId, SHARE_FAILED, PipelineRows.shareId(hearing), payload(hearing, SHARE_FAILED, null, null));

            applied(eventId);
            assertThat(batch(PipelineRows.BULK)).containsEntry("status", "FAILED").containsEntry("hearing_count", 1)
                    .containsEntry("done_count", 0).containsEntry("failed_count", 1);
        }

        @Test
        void a_later_batchs_outcome_should_replace_the_label() {
            final UUID hearing = UUID.randomUUID();
            waitingOnStep(hearing, "share", "IN_PROGRESS");
            final UUID eventId = UUID.randomUUID();
            publish(eventId, MANAGE, PipelineRows.shareId(hearing), payload(hearing, MANAGE, "STATE", "999"));
            applied(eventId);
            assertThat(search(hearing).labelled()).containsExactly(hearing);

            laterBatch(OTHER_BULK, PipelineRows.USER);
            otherRow(OTHER_BULK, hearing, "NOT_ELIGIBLE");

            assertThat(search(hearing).labelled()).isEmpty();
            assertThat(batchState.snapshot(Set.of(hearing), HEARING_DATE, OTHER_USER).labelled()).isEmpty();
        }

        @Test
        void a_failure_in_the_roll_up_should_roll_back_the_row_and_slot_and_leave_the_event_received_and_counted() {
            final UUID hearing = UUID.randomUUID();
            waitingOnStep(hearing, "share", "IN_PROGRESS");
            final Map<String, Object> before = PipelineRows.read(jdbc, hearing);
            final UUID eventId = UUID.randomUUID();
            jdbc.sql("ALTER TABLE bulk_resulting ADD CONSTRAINT synthetic_rollup_failure CHECK (failed_count = 0) "
                    + "NOT VALID").update();
            try {
                publish(eventId, SHARE_FAILED, PipelineRows.shareId(hearing), payload(hearing, SHARE_FAILED, null,
                        null));

                await().atMost(PATIENCE).until(() -> keptCount() == 1 && jdbc.sql(
                                "SELECT failure_count FROM bulk_event_inbox WHERE event_id = :e").param("e", eventId)
                        .query(Integer.class).single() == 1);
            } finally {
                jdbc.sql("ALTER TABLE bulk_resulting DROP CONSTRAINT synthetic_rollup_failure").update();
            }
            assertThat(kept(eventId)).containsEntry("state", "RECEIVED");
            assertThat(PipelineRows.read(jdbc, hearing)).isEqualTo(before);
            assertThat(slots()).containsEntry("slot_freed", 0L);
            assertThat(owner(hearing)).isEmpty();
            assertThat(batch(PipelineRows.BULK)).containsEntry("status", "IN_PROGRESS").containsEntry("failed_count", 0);

            jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now()").update();
            sweep.run();

            assertThat(kept(eventId)).containsEntry("state", "APPLIED").containsEntry("reason", "CHANGED");
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "NOT_ELIGIBLE");
        }
    }

    @Nested
    @DisplayName("Share success through the broker (rule 7; US1 sc 1 to 3 and 7, US4 sc 1, US6 sc 2; FR-016, FR-023)")
    class ShareSuccess {

        private static final String NOT_SHARED_DETAIL = "step=share;attempt=1;event=synthetic";

        private static String shareId(final UUID bulkId, final UUID hearing, final int attempt) {
            return bulkId + ":" + hearing + ":" + PipelineRows.DAY + ":" + attempt + ":share";
        }

        /** The row waiting on its share, as 004 records it at (b), claimed by a worker, holding a slot. */
        private void waitingOnShare(final UUID hearing) {
            final String share = PipelineRows.shareId(hearing);
            PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "SHARE_SENT", "command_correlation_id = '" + share
                    + "', share_correlation_ids = ARRAY['" + share + "'], confirmed_defendant_ids = '{" + D1 + ","
                    + D2 + "}', version_read = 3, attempts = 1, step_started_at = now(), claim_owner = 'w', "
                    + "claim_token = gen_random_uuid(), claim_expires_at = now() + interval '2 minutes', "
                    + "claim_deadline_at = now() + interval '90 seconds', next_attempt_at = now() + interval '1 minute'");
            holdSlot(PipelineRows.BULK, hearing, SLOT);
        }

        /** A row 006 gave up as NOT_SHARED in attempt 2, both attempts' shares recorded; the batch FAILED. */
        private void givenUpAsNotShared(final UUID hearing) {
            PipelineRows.row(jdbc, hearing, "NOT_SHARED", "SHARE_SENT", "attempt = 2, command_correlation_id = '"
                    + shareId(PipelineRows.BULK, hearing, 2) + "', share_correlation_ids = ARRAY['"
                    + PipelineRows.shareId(hearing) + "', '" + shareId(PipelineRows.BULK, hearing, 2)
                    + "'], failure_code = 'SYNTHETIC_GIVE_UP', failure_detail = '" + NOT_SHARED_DETAIL
                    + "', next_attempt_at = NULL");
            jdbc.sql("UPDATE bulk_resulting SET status = 'FAILED', failed_count = 1 WHERE bulk_id = :b")
                    .param("b", PipelineRows.BULK).update();
        }

        private Map<String, Object> rowOf(final UUID bulkId, final UUID hearing) {
            return jdbc.sql("""
                            SELECT status, failure_code, failure_detail, row_version, inflight_slot,
                                   claim_token IS NULL AS unclaimed, next_attempt_at IS NULL AS not_due,
                                   command_correlation_id, array_to_string(share_correlation_ids, ',') AS share_ids,
                                   shared_by, shared_at
                            FROM bulk_resulting_hearing WHERE bulk_id = :b AND hearing_id = :h""")
                    .param("b", bulkId).param("h", hearing).query().singleRow();
        }

        /** Whether the row records the submitter as its sharer and the kept event's receipt as its shared time. */
        private boolean sharedBySubmitterAtReceipt(final UUID eventId, final UUID hearing) {
            return jdbc.sql("""
                            SELECT h.shared_by = b.created_by AND h.shared_at = k.received_at
                            FROM bulk_resulting_hearing h JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                                 JOIN bulk_event_inbox k ON k.event_id = :e
                            WHERE h.hearing_id = :h""").param("e", eventId).param("h", hearing)
                    .query(Boolean.class).single();
        }

        private Map<String, Object> slot(final int token) {
            return jdbc.sql("SELECT bulk_id, hearing_id FROM bulk_inflight WHERE token_id = :t").param("t", token)
                    .query().singleRow();
        }

        private void appliedAs(final UUID eventId, final String reason) {
            await().atMost(PATIENCE).until(() -> "APPLIED".equals(kept(eventId).get("state")));
            assertThat(kept(eventId)).containsEntry("reason", reason);
            assertThat(jdbc.sql("SELECT failure_count FROM bulk_event_inbox WHERE event_id = :e").param("e", eventId)
                    .query(Integer.class).single()).isZero();
        }

        @Test
        void an_empty_payload_success_should_make_the_row_success_free_its_slot_and_leave_every_search() {
            final UUID hearing = UUID.randomUUID();
            waitingOnShare(hearing);
            assertThat(search(hearing).inFlightCount()).isOne();
            final UUID eventId = UUID.randomUUID();

            publish(eventId, SUCCESS, PipelineRows.shareId(hearing), "");

            appliedAs(eventId, "CHANGED");
            final Map<String, Object> row = rowOf(PipelineRows.BULK, hearing);
            assertThat(row).containsEntry("status", "SUCCESS").containsEntry("unclaimed", true)
                    .containsEntry("not_due", true).containsEntry("command_correlation_id", PipelineRows.shareId(hearing))
                    .containsEntry("share_ids", PipelineRows.shareId(hearing));
            assertThat(sharedBySubmitterAtReceipt(eventId, hearing)).isTrue();
            assertThat(row.get("failure_code")).isNull();
            assertThat(row.get("failure_detail")).isNull();
            assertThat(row.get("inflight_slot")).isNull();
            assertThat(slot(SLOT).get("hearing_id")).isNull();
            assertThat(batch(PipelineRows.BULK)).containsEntry("status", "COMPLETED").containsEntry("done_count", 1)
                    .containsEntry("failed_count", 0);
            final BatchSnapshot search = search(hearing);
            assertThat(search.inFlight()).isEmpty();
            assertThat(search.labelled()).isEmpty();
            assertThat(search.sharedByBulk()).containsExactly(hearing);
            assertThat(search.inFlightCount()).as("one lower").isZero();
            assertThat(batchState.snapshot(Set.of(hearing), HEARING_DATE, OTHER_USER).sharedByBulk())
                    .as("no user's search lists it").containsExactly(hearing);
            assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(".*")))).as("no hearing command").isEmpty();
        }

        @Test
        void a_second_success_of_one_share_should_change_nothing() {
            final UUID hearing = UUID.randomUUID();
            waitingOnShare(hearing);
            final UUID first = UUID.randomUUID();
            publish(first, SUCCESS, PipelineRows.shareId(hearing), "");
            appliedAs(first, "CHANGED");
            final Map<String, Object> row = rowOf(PipelineRows.BULK, hearing);
            final Map<String, Object> rolledUp = batch(PipelineRows.BULK);
            final UUID second = UUID.randomUUID();

            publish(second, SUCCESS, PipelineRows.shareId(hearing), savedPayload(hearing));

            appliedAs(second, "ALREADY_RECORDED");
            assertThat(rowOf(PipelineRows.BULK, hearing)).as("shared_by and shared_at included").isEqualTo(row);
            assertThat(sharedBySubmitterAtReceipt(first, hearing)).as("still the first success's receipt").isTrue();
            assertThat(batch(PipelineRows.BULK)).isEqualTo(rolledUp);
        }

        @Test
        void a_late_success_from_an_earlier_attempts_share_should_make_a_not_shared_row_success_and_its_batch_completed() {
            final UUID hearing = UUID.randomUUID();
            givenUpAsNotShared(hearing);
            assertThat(search(hearing).labelled()).containsExactly(hearing);
            final UUID eventId = UUID.randomUUID();

            publish(eventId, SUCCESS, PipelineRows.shareId(hearing), savedPayload(hearing));

            appliedAs(eventId, "CHANGED");
            final Map<String, Object> row = rowOf(PipelineRows.BULK, hearing);
            assertThat(row).containsEntry("status", "SUCCESS")
                    .containsEntry("command_correlation_id", shareId(PipelineRows.BULK, hearing, 2));
            assertThat(sharedBySubmitterAtReceipt(eventId, hearing)).isTrue();
            assertThat(row.get("failure_code")).isNull();
            assertThat(row.get("failure_detail")).isNull();
            assertThat(batch(PipelineRows.BULK)).containsEntry("status", "COMPLETED").containsEntry("done_count", 1)
                    .containsEntry("failed_count", 0);
            final BatchSnapshot search = search(hearing);
            assertThat(search.labelled()).isEmpty();
            assertThat(search.sharedByBulk()).containsExactly(hearing);
        }

        @Test
        void batch_ones_late_success_after_batch_two_took_the_hearing_should_leave_batch_two_unchanged() {
            final UUID hearing = UUID.randomUUID();
            givenUpAsNotShared(hearing);
            laterBatch(OTHER_BULK, OTHER_USER);
            otherRow(OTHER_BULK, hearing, "IN_PROGRESS");
            holdSlot(OTHER_BULK, hearing, SLOT);
            final Map<String, Object> batchTwoRow = rowOf(OTHER_BULK, hearing);
            final Map<String, Object> batchTwo = batch(OTHER_BULK);
            final UUID eventId = UUID.randomUUID();

            publish(eventId, SUCCESS, PipelineRows.shareId(hearing), savedPayload(hearing));

            appliedAs(eventId, "CHANGED");
            assertThat(rowOf(PipelineRows.BULK, hearing)).containsEntry("status", "SUCCESS");
            assertThat(batch(PipelineRows.BULK)).containsEntry("status", "COMPLETED").containsEntry("done_count", 1);
            assertThat(rowOf(OTHER_BULK, hearing)).isEqualTo(batchTwoRow);
            assertThat(batch(OTHER_BULK)).isEqualTo(batchTwo);
            assertThat(slot(SLOT)).containsEntry("bulk_id", OTHER_BULK).containsEntry("hearing_id", hearing);
            final BatchSnapshot userB = batchState.snapshot(Set.of(hearing), HEARING_DATE, OTHER_USER);
            assertThat(userB.inFlight()).containsExactly(hearing);
            assertThat(userB.inFlightCount()).isOne();
        }

        @Test
        void an_early_success_should_wait_then_be_applied_once_the_row_records_the_share() {
            final UUID hearing = UUID.randomUUID();
            waitingOn(hearing, D2, "{" + D1 + "}");
            final UUID early = UUID.randomUUID();

            publish(early, SUCCESS, PipelineRows.shareId(hearing), "");
            await().atMost(PATIENCE).until(() -> "AWAITING_COMMAND".equals(kept(early).get("reason")));
            assertThat(kept(early)).containsEntry("state", "RECEIVED");
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "IN_PROGRESS");

            PipelineRows.confirm(jdbc, hearing, D2);
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing
                               SET step = 'SHARE_SENT', command_correlation_id = :id,
                                   share_correlation_ids = array_append(share_correlation_ids, :id),
                                   row_version = row_version + 1
                             WHERE hearing_id = :h""").param("id", PipelineRows.shareId(hearing)).param("h", hearing)
                    .update();
            jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now()").update();
            sweep.run();

            assertThat(kept(early)).containsEntry("state", "APPLIED").containsEntry("reason", "CHANGED");
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("status", "SUCCESS");
        }

        @Test
        void an_early_success_once_the_row_went_final_first_should_be_applied_with_no_change() {
            final UUID hearing = UUID.randomUUID();
            waitingOn(hearing, D1, "{}");
            final UUID early = UUID.randomUUID();
            publish(early, SUCCESS, PipelineRows.shareId(hearing), "");
            await().atMost(PATIENCE).until(() -> "AWAITING_COMMAND".equals(kept(early).get("reason")));
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing
                               SET status = 'TECHNICAL_FAILURE', failure_code = 'REQUEST_REJECTED',
                                   next_attempt_at = NULL, row_version = row_version + 1
                             WHERE hearing_id = :h""").param("h", hearing).update();
            final Map<String, Object> settled = PipelineRows.read(jdbc, hearing);
            jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now()").update();

            sweep.run();

            assertThat(kept(early)).containsEntry("state", "APPLIED").containsEntry("reason", "ROW_FINAL");
            assertThat(PipelineRows.read(jdbc, hearing)).isEqualTo(settled);
        }
    }

    @Nested
    @DisplayName("The batch roll-up across the new outcomes (US6 sc 1 to 3, US4 sc 1; FR-023)")
    class Rollup {

        private static final UUID SHARER = UUID.fromString("99999999-9999-4999-8999-999999999991");
        private static final UUID OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000001");
        private static final String STATUS = "status";
        private static final String APPLIED = "APPLIED";

        private static String sharePath(final UUID hearing) {
            return "/hearing-query-api/query/api/rest/hearing/hearings/" + hearing + "/2026-12-01/share-results";
        }

        /** A row whose attempt-1 share is recorded as sent, holding the given slot, as 004 records it at (b). */
        private void sentShare(final UUID hearing, final int slot) {
            final String share = PipelineRows.shareId(hearing);
            PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "SHARE_SENT", "command_correlation_id = '" + share
                    + "', share_correlation_ids = ARRAY['" + share + "'], confirmed_defendant_ids = '{" + D1 + ","
                    + D2 + "}', version_read = 3, attempts = 1, step_started_at = now(), "
                    + "next_attempt_at = now() + interval '1 minute'");
            holdSlot(PipelineRows.BULK, hearing, slot);
        }

        /** A row 003 recorded as not taken (another batch held the hearing at submit). */
        private void notTaken(final UUID hearing) {
            jdbc.sql("""
                            INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, attempt)
                            VALUES (:b, :h, 'NOT_TAKEN', 0)""")
                    .param("b", PipelineRows.BULK).param("h", hearing).update();
        }

        /** Hearing's shared results for the day: the one offence shared by another batch only. */
        private void sharedByAnotherBatch(final UUID hearing) {
            WIREMOCK.stubFor(get(urlPathEqualTo(sharePath(hearing))).willReturn(okJson("""
                    {"resultLines": [{"resultLineId": "%s", "offenceId": "%s", "sharedDate": "2026-12-01",
                     "delegatedPowers": {"userId": "%s"}}]}"""
                    .formatted(ResultLineIds.lineId(OTHER_BULK, hearing, OFFENCE, 0), OFFENCE, SHARER))));
        }

        private static String rejection(final UUID hearing, final String type, final String code) {
            return (", \"hearingId\": \"%s\", \"error\": {\"type\": \"%s\", \"code\": \"%s\", "
                    + "\"reason\": \"Synthetic free text\"}, \"info\": {\"hearingDay\": \"2026-12-01\", "
                    + "\"lastUpdatedVersion\": 3}").formatted(hearing, type, code);
        }

        private static String validation(final UUID hearing) {
            return ", \"hearingId\": \"%s\", \"hearingDay\": \"2026-12-01\", \"rulesEvaluated\": [\"SYN-1\"]"
                    .formatted(hearing);
        }

        private void appliedAsChanged(final UUID... eventIds) {
            for (final UUID eventId : eventIds) {
                await().atMost(PATIENCE).until(() -> jdbc.sql(
                                "SELECT count(*) FROM bulk_event_inbox WHERE event_id = :e AND state = 'APPLIED'")
                        .param("e", eventId).query(Integer.class).single() == 1);
                assertThat(kept(eventId)).containsEntry("reason", "CHANGED");
            }
        }

        private Map<String, Object> counts() {
            return jdbc.sql("""
                            SELECT status, hearing_count, done_count, failed_count, not_taken_count FROM bulk_resulting
                            WHERE bulk_id = :b""").param("b", PipelineRows.BULK).query().singleRow();
        }

        private long slotsHeld() {
            return jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Long.class)
                    .single();
        }

        private String statusOf(final UUID hearing) {
            return (String) PipelineRows.read(jdbc, hearing).get(STATUS);
        }

        private Map<String, Object> refusedRow() {
            return jdbc.sql("""
                            SELECT status, step, taken_by_bulk_id, row_version, failure_code, inflight_slot, updated_at
                            FROM bulk_resulting_hearing WHERE bulk_id = :b""")
                    .param("b", PipelineRows.BULK).query().singleRow();
        }

        private Map<String, Object> inbox(final UUID eventId) {
            return jdbc.sql("""
                            SELECT state, reason, failure_count, read_claim_token IS NULL AS unclaimed
                            FROM bulk_event_inbox WHERE event_id = :e""").param("e", eventId).query().singleRow();
        }

        @Test
        void a_batch_of_five_with_one_not_taken_settled_by_events_should_be_partial_two_done_two_not_done_one_not_taken() {
            final UUID skipped = UUID.randomUUID();
            final UUID success = UUID.randomUUID();
            final UUID elsewhere = UUID.randomUUID();
            final UUID refused = UUID.randomUUID();
            final UUID invalid = UUID.randomUUID();
            notTaken(skipped);
            sentShare(success, 3);
            sentShare(elsewhere, 4);
            sentShare(refused, 5);
            sentShare(invalid, 6);
            jdbc.sql("UPDATE bulk_resulting SET hearing_count = 5, not_taken_count = 1 WHERE bulk_id = :b")
                    .param("b", PipelineRows.BULK).update();
            sharedByAnotherBatch(elsewhere);
            final UUID first = UUID.randomUUID();
            final UUID second = UUID.randomUUID();
            final UUID third = UUID.randomUUID();
            final UUID last = UUID.randomUUID();

            publish(first, SUCCESS, PipelineRows.shareId(success), "");
            publish(second, MANAGE, PipelineRows.shareId(elsewhere), rejection(elsewhere, "STATE", "207"));
            publish(third, SHARE_FAILED, PipelineRows.shareId(refused), savedPayload(refused));
            appliedAsChanged(first, second, third);

            assertThat(counts()).as("one row still open").containsEntry(STATUS, "IN_PROGRESS")
                    .containsEntry("hearing_count", 5).containsEntry("done_count", 2).containsEntry("failed_count", 1)
                    .containsEntry("not_taken_count", 1);

            publish(last, VALIDATION, PipelineRows.shareId(invalid), validation(invalid));
            appliedAsChanged(last);

            assertThat(statusOf(skipped)).isEqualTo("NOT_TAKEN");
            assertThat(statusOf(success)).isEqualTo("SUCCESS");
            assertThat(statusOf(elsewhere)).isEqualTo("SHARED_ELSEWHERE");
            assertThat(statusOf(refused)).isEqualTo("NOT_ELIGIBLE");
            assertThat(statusOf(invalid)).isEqualTo("VALIDATION_FAILED");
            assertThat(counts()).containsEntry(STATUS, "PARTIAL").containsEntry("hearing_count", 5)
                    .containsEntry("done_count", 2).containsEntry("failed_count", 2).containsEntry("not_taken_count", 1);
            assertThat(slotsHeld()).as("every slot freed").isZero();
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(sharePath(elsewhere))));
            assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(".*")))).as("no hearing command").isEmpty();
        }

        @Test
        void a_batch_with_one_row_parked_unconfirmed_should_stay_in_progress_once_the_others_settle() {
            final UUID success = UUID.randomUUID();
            final UUID conflict = UUID.randomUUID();
            sentShare(success, 3);
            sentShare(conflict, 4);
            final UUID shared = UUID.randomUUID();
            final UUID parked = UUID.randomUUID();

            publish(parked, MANAGE, PipelineRows.shareId(conflict), rejection(conflict, "VERSION", "102"));
            appliedAsChanged(parked);
            publish(shared, SUCCESS, PipelineRows.shareId(success), "");
            appliedAsChanged(shared);

            assertThat(statusOf(success)).isEqualTo("SUCCESS");
            assertThat(PipelineRows.read(jdbc, conflict)).containsEntry(STATUS, "UNCONFIRMED")
                    .containsEntry("failure_code", "CONFLICT_PENDING");
            assertThat(counts()).containsEntry(STATUS, "IN_PROGRESS").containsEntry("hearing_count", 2)
                    .containsEntry("done_count", 1).containsEntry("failed_count", 0);
        }

        @Test
        void the_new_outcomes_naming_a_refused_batch_should_be_dropped_and_the_batch_should_stay_refused() {
            final UUID hearing = UUID.randomUUID();
            laterBatch(OTHER_BULK, OTHER_USER);
            jdbc.sql("""
                            INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt,
                                                                next_attempt_at)
                            VALUES (:b, :h, 'IN_PROGRESS', 'READ', 1, now() + interval '1 hour')""")
                    .param("b", OTHER_BULK).param("h", hearing).update();
            jdbc.sql("""
                            INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, taken_by_bulk_id)
                            VALUES (:b, :h, 'NOT_TAKEN', :holder)""")
                    .param("b", PipelineRows.BULK).param("h", hearing).param("holder", OTHER_BULK).update();
            jdbc.sql("""
                            UPDATE bulk_resulting SET status = 'REFUSED', hearing_count = 1, not_taken_count = 1
                            WHERE bulk_id = :b""").param("b", PipelineRows.BULK).update();
            final Map<String, Object> before = counts();
            final Map<String, Object> refusedRow = refusedRow();
            final UUID marker = UUID.randomUUID();

            publish(UUID.randomUUID(), SAVED, PipelineRows.saveId(hearing), savedPayload(hearing));
            publish(UUID.randomUUID(), SUCCESS, PipelineRows.shareId(hearing), "");
            publish(UUID.randomUUID(), MANAGE, PipelineRows.shareId(hearing), rejection(hearing, "STATE", "207"));
            publish(UUID.randomUUID(), MANAGE, PipelineRows.shareId(hearing), rejection(hearing, "STATE", "206"));
            publish(UUID.randomUUID(), SHARE_FAILED, PipelineRows.shareId(hearing), savedPayload(hearing));
            publish(UUID.randomUUID(), VALIDATION, PipelineRows.shareId(hearing), validation(hearing));
            publish(marker, SUCCESS, OTHER_BULK + ":" + hearing + ":" + PipelineRows.DAY + ":1:share", "");

            await().atMost(PATIENCE).until(() -> jdbc.sql("""
                            SELECT count(*) FROM bulk_event_inbox WHERE event_id = :e AND reason = 'AWAITING_COMMAND'""")
                    .param("e", marker).query(Integer.class).single() == 1);
            assertThat(keptCount()).as("only the marker kept").isOne();
            assertThat(counts()).isEqualTo(before).containsEntry(STATUS, "REFUSED");
            assertThat(refusedRow()).isEqualTo(refusedRow);
            assertThat(owner(hearing)).isEmpty();
            assertThat(WIREMOCK.findAll(getRequestedFor(urlPathMatching(".*")))).as("no shared-results read").isEmpty();
        }

        @Test
        void redeliveries_of_the_new_outcomes_should_change_nothing_twice() {
            final UUID save = UUID.randomUUID();
            final UUID success = UUID.randomUUID();
            final UUID elsewhere = UUID.randomUUID();
            final UUID refused = UUID.randomUUID();
            final UUID invalid = UUID.randomUUID();
            waitingOnSave(save, "IN_PROGRESS", "");
            sentShare(success, 3);
            sentShare(elsewhere, 4);
            sentShare(refused, 5);
            sentShare(invalid, 6);
            sharedByAnotherBatch(elsewhere);
            final UUID saved = UUID.randomUUID();
            final UUID shared = UUID.randomUUID();
            final UUID sharedElsewhere = UUID.randomUUID();
            final UUID notEligible = UUID.randomUUID();
            final UUID validationFailed = UUID.randomUUID();
            publish(saved, SAVED, PipelineRows.saveId(save), savedPayload(save));
            publish(shared, SUCCESS, PipelineRows.shareId(success), "");
            publish(sharedElsewhere, MANAGE, PipelineRows.shareId(elsewhere), rejection(elsewhere, "STATE", "207"));
            publish(notEligible, SHARE_FAILED, PipelineRows.shareId(refused), savedPayload(refused));
            publish(validationFailed, VALIDATION, PipelineRows.shareId(invalid), validation(invalid));
            appliedAsChanged(saved, shared, sharedElsewhere, notEligible, validationFailed);
            final List<UUID> hearings = List.of(save, success, elsewhere, refused, invalid);
            final List<UUID> events = List.of(saved, shared, sharedElsewhere, notEligible, validationFailed);
            final List<Map<String, Object>> rowsBefore = new ArrayList<>();
            hearings.forEach(hearing -> rowsBefore.add(PipelineRows.read(jdbc, hearing)));
            final List<Map<String, Object>> inboxBefore = new ArrayList<>();
            events.forEach(eventId -> inboxBefore.add(inbox(eventId)));
            final Map<String, Object> batchBefore = counts();
            final List<Map<String, Object>> ownerBefore = owner(save);
            assertThat(ownerBefore).hasSize(1);
            assertThat(batchBefore).containsEntry("done_count", 2).containsEntry("failed_count", 2);

            publish(saved, SAVED, PipelineRows.saveId(save), savedPayload(save));
            publish(shared, SUCCESS, PipelineRows.shareId(success), "");
            publish(sharedElsewhere, MANAGE, PipelineRows.shareId(elsewhere), rejection(elsewhere, "STATE", "207"));
            publish(notEligible, SHARE_FAILED, PipelineRows.shareId(refused), savedPayload(refused));
            publish(validationFailed, VALIDATION, PipelineRows.shareId(invalid), validation(invalid));
            final UUID marker = UUID.randomUUID();
            final UUID later = UUID.randomUUID();
            waitingOn(later, D1, "{}");
            publish(marker, ATTENDANCE, attendanceId(later, D1), attendancePayload(later, D1.toString()));

            await().atMost(PATIENCE).until(() -> keptCount() == events.size() + 1
                    && APPLIED.equals(kept(marker).get("state")));
            final List<Map<String, Object>> rowsAfter = new ArrayList<>();
            hearings.forEach(hearing -> rowsAfter.add(PipelineRows.read(jdbc, hearing)));
            final List<Map<String, Object>> inboxAfter = new ArrayList<>();
            events.forEach(eventId -> inboxAfter.add(inbox(eventId)));
            assertThat(rowsAfter).isEqualTo(rowsBefore);
            assertThat(inboxAfter).isEqualTo(inboxBefore);
            assertThat(counts()).isEqualTo(batchBefore);
            assertThat(owner(save)).isEqualTo(ownerBefore);
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(sharePath(elsewhere))));
        }
    }

    @Nested
    @DisplayName("Logging: identifiers and codes only (FR-010, FR-025, FR-026)")
    class Logging {

        private static final UUID BATCH_REF = UUID.fromString("ba000000-0000-4000-8000-000000000001");
        private static final String FREE_TEXT = "Synthetic free text for the log scan";
        private static final String EVENT_ID = "eventId";
        private static final String EVENT_NAME = "eventName";
        private static final String BULK_ID = "bulkId";
        private static final String HEARING_ID = "hearingId";
        private static final String STEP = "step";
        private static final String ATTEMPT = "attempt";
        private static final String FROM = "fromStatus";
        private static final String TO = "toStatus";
        private static final String FAILURE_CODE = "failureCode";
        private static final String ERROR_TYPE = "hearingErrorType";
        private static final String ERROR_CODE = "hearingErrorCode";
        private static final String COMMAND_REF = "commandRef";
        private static final String IN_PROGRESS = "IN_PROGRESS";
        private static final Pattern DETAIL = Pattern.compile(
                "(step|attempt|event|type|code)=[A-Za-z0-9_.-]+(;(step|attempt|event|type|code)=[A-Za-z0-9_.-]+)*");

        private String rejection(final UUID hearing, final String type, final String code) {
            return (", \"hearingId\": \"%s\", \"error\": {\"type\": \"%s\", \"code\": \"%s\", \"reason\": \"%s\"}, "
                    + "\"info\": {\"hearingDay\": \"2026-12-01\", \"lastUpdatedVersion\": 3}")
                    .formatted(hearing, type, code, FREE_TEXT);
        }

        private void sentShare(final UUID hearing) {
            PipelineRows.row(jdbc, hearing, IN_PROGRESS, "SHARE_SENT", "command_correlation_id = '"
                    + PipelineRows.shareId(hearing) + "', share_correlation_ids = ARRAY['" + PipelineRows.shareId(hearing)
                    + "'], version_read = 3, next_attempt_at = now() + interval '1 minute'");
        }

        private void withheld() {
            jdbc.sql("UPDATE bulk_resulting SET batch_ref = :r WHERE bulk_id = :b").param("r", BATCH_REF)
                    .param("b", PipelineRows.BULK).update();
        }

        /** The lines about one kept event: those whose MDC names it. */
        private List<ILoggingEvent> about(final List<ILoggingEvent> lines, final UUID eventId) {
            return lines.stream().filter(line -> eventId.toString().equals(line.getMDCPropertyMap().get(EVENT_ID)))
                    .toList();
        }

        /** The one INFO line about an applied event, its MDC. */
        private Map<String, String> appliedLine(final List<ILoggingEvent> lines, final UUID eventId) {
            final List<ILoggingEvent> found = about(lines, eventId);
            assertThat(found).as("one line about event " + eventId).hasSize(1);
            assertThat(found.getFirst().getLevel()).isEqualTo(Level.INFO);
            return found.getFirst().getMDCPropertyMap();
        }

        private static String everything(final ILoggingEvent line) {
            final StringBuilder all = new StringBuilder(line.getFormattedMessage()).append(' ')
                    .append(line.getMDCPropertyMap());
            if (line.getArgumentArray() != null) {
                for (final Object argument : line.getArgumentArray()) {
                    all.append(' ').append(argument);
                }
            }
            return all.toString();
        }

        @Test
        @DisplayName("FR-010: an event kept in ERROR at receipt is logged once at WARN with its ids")
        void an_event_kept_in_error_at_receipt_should_be_logged_once_at_warn_with_its_ids() {
            final UUID hearing = UUID.randomUUID();
            waitingOn(hearing, D1, "{}");
            final UUID mismatched = UUID.randomUUID();
            final List<ILoggingEvent> lines;

            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                publish(mismatched, ATTENDANCE, attendanceId(hearing, D1), attendancePayload(hearing, D2.toString()));
                await().atMost(PATIENCE).until(() -> keptCount() == 1 && "ERROR".equals(kept(mismatched).get("state")));
                lines = capture.quietEvents();
            }

            final List<ILoggingEvent> found = about(lines, mismatched);
            assertThat(found).as("one line about the event").hasSize(1);
            assertThat(found.getFirst().getLevel()).isEqualTo(Level.WARN);
            assertThat(found.getFirst().getFormattedMessage()).startsWith("Kept event in ERROR")
                    .contains("PAYLOAD_MISMATCH");
            assertThat(found.getFirst().getMDCPropertyMap()).containsEntry(EVENT_NAME, ATTENDANCE)
                    .containsEntry(BULK_ID, PipelineRows.BULK.toString()).containsEntry(HEARING_ID, hearing.toString())
                    .containsEntry(STEP, "att").containsEntry(ATTEMPT, "1").doesNotContainKey("batchRef");
            assertThat(lines).map(Logging::everything)
                    .noneMatch(line -> line.contains(attendanceId(hearing, D1)) || line.contains(D1.toString())
                            || line.contains(D2.toString()));
        }

        @Test
        @DisplayName("FR-010: an event made ERROR by its failed applications is logged once at WARN, by its batchRef")
        void an_event_failed_to_the_limit_should_be_logged_once_at_warn_by_its_batch_ref_when_the_bulk_id_is_withheld() {
            withheld();
            final UUID hearing = UUID.randomUUID();
            sentShare(hearing);
            final UUID eventId = UUID.randomUUID();
            final List<ILoggingEvent> lines;
            jdbc.sql("ALTER TABLE bulk_resulting ADD CONSTRAINT synthetic_rollup_failure CHECK (failed_count = 0) "
                    + "NOT VALID").update();
            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                publish(eventId, SHARE_FAILED, PipelineRows.shareId(hearing), savedPayload(hearing));
                await().atMost(PATIENCE).until(() -> keptCount() == 1 && jdbc.sql(
                                "SELECT failure_count FROM bulk_event_inbox WHERE event_id = :e").param("e", eventId)
                        .query(Integer.class).single() == 1);
                for (int run = 0; run < 4; run++) {
                    jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now()").update();
                    sweep.run();
                }
                lines = capture.quietEvents();
            } finally {
                jdbc.sql("ALTER TABLE bulk_resulting DROP CONSTRAINT synthetic_rollup_failure").update();
            }

            assertThat(kept(eventId)).containsEntry("state", "ERROR").containsEntry("reason", "FAILED_REPEATEDLY");
            final List<ILoggingEvent> found = about(lines, eventId);
            assertThat(found).as("one line about the event").hasSize(1);
            assertThat(found.getFirst().getLevel()).isEqualTo(Level.WARN);
            assertThat(found.getFirst().getFormattedMessage()).startsWith("Kept event in ERROR")
                    .contains("FAILED_REPEATEDLY");
            assertThat(found.getFirst().getMDCPropertyMap()).containsEntry(EVENT_NAME, SHARE_FAILED)
                    .containsEntry("batchRef", BATCH_REF.toString()).containsEntry(HEARING_ID, hearing.toString())
                    .containsEntry(STEP, "share").containsEntry(ATTEMPT, "1")
                    .containsEntry(COMMAND_REF, BATCH_REF + ":" + hearing + ":2026-12-01:1:share")
                    .doesNotContainKey(BULK_ID);
            assertThat(lines).map(Logging::everything).noneMatch(line -> line.contains(PipelineRows.BULK.toString()));
        }

        @Test
        @DisplayName("FR-025: each outcome's line carries identifiers and codes, a mapped pair's type and code only")
        void each_outcome_should_be_logged_with_identifiers_and_codes_only() {
            final UUID refusedSave = UUID.randomUUID();
            final UUID unrecognised = UUID.randomUUID();
            final UUID conflict = UUID.randomUUID();
            final UUID attended = UUID.randomUUID();
            final UUID shared = UUID.randomUUID();
            final UUID allSharedOnSave = UUID.randomUUID();
            waitingOnSave(refusedSave, IN_PROGRESS, "");
            waitingOnSave(allSharedOnSave, IN_PROGRESS, "");
            sentShare(unrecognised);
            sentShare(conflict);
            waitingOn(attended, D1, "{}");
            sentShare(shared);
            final UUID notPermitted = UUID.randomUUID();
            final UUID unmapped = UUID.randomUUID();
            final UUID version = UUID.randomUUID();
            final UUID attendance = UUID.randomUUID();
            final UUID success = UUID.randomUUID();
            final UUID saveState207 = UUID.randomUUID();
            final List<UUID> events = List.of(notPermitted, unmapped, version, attendance, success, saveState207);
            final List<String> received = List.of(PipelineRows.saveId(refusedSave), PipelineRows.shareId(unrecognised),
                    PipelineRows.shareId(conflict), attendanceId(attended, D1), PipelineRows.shareId(shared),
                    PipelineRows.saveId(allSharedOnSave));
            final List<ILoggingEvent> lines;

            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                publish(notPermitted, MANAGE, received.get(0), rejection(refusedSave, "STATE", "201"));
                publish(unmapped, MANAGE, received.get(1), rejection(unrecognised, "STATE", "999"));
                publish(version, MANAGE, received.get(2), rejection(conflict, "VERSION", "102"));
                publish(attendance, ATTENDANCE, received.get(3), attendancePayload(attended, D1.toString()));
                publish(success, SUCCESS, received.get(4), savedPayload(shared));
                publish(saveState207, MANAGE, received.get(5), rejection(allSharedOnSave, "STATE", "207"));
                await().atMost(PATIENCE).until(() -> keptCount() == events.size()
                        && events.stream().allMatch(eventId -> "APPLIED".equals(kept(eventId).get("state"))));
                lines = capture.quietEvents();
            }

            assertThat(appliedLine(lines, notPermitted)).containsEntry(EVENT_NAME, MANAGE)
                    .containsEntry(EVENT_ID, notPermitted.toString()).containsEntry(BULK_ID, PipelineRows.BULK.toString())
                    .containsEntry(HEARING_ID, refusedSave.toString()).containsEntry(STEP, "save")
                    .containsEntry(ATTEMPT, "1").containsEntry(FROM, IN_PROGRESS).containsEntry(TO, "NOT_ELIGIBLE")
                    .containsEntry(FAILURE_CODE, "SAVE_RESULTS_NOT_PERMITTED").containsEntry(ERROR_TYPE, "STATE")
                    .containsEntry(ERROR_CODE, "201");
            assertThat(appliedLine(lines, unmapped)).containsEntry(HEARING_ID, unrecognised.toString())
                    .containsEntry(STEP, "share").containsEntry(FROM, IN_PROGRESS).containsEntry(TO, "TECHNICAL_FAILURE")
                    .containsEntry(FAILURE_CODE, "UNRECOGNISED_HEARING_ERROR").doesNotContainKey(ERROR_TYPE)
                    .doesNotContainKey(ERROR_CODE);
            assertThat(appliedLine(lines, version)).containsEntry(HEARING_ID, conflict.toString())
                    .containsEntry(TO, "UNCONFIRMED").containsEntry(FAILURE_CODE, "CONFLICT_PENDING")
                    .containsEntry(ERROR_TYPE, "VERSION").containsEntry(ERROR_CODE, "102");
            assertThat(appliedLine(lines, attendance)).containsEntry(EVENT_NAME, ATTENDANCE)
                    .containsEntry(HEARING_ID, attended.toString()).containsEntry(STEP, "att")
                    .containsEntry(FROM, IN_PROGRESS).containsEntry(TO, IN_PROGRESS)
                    .containsEntry(COMMAND_REF, PipelineRows.BULK + ":" + attended + ":2026-12-01:1:att:1")
                    .doesNotContainKey(FAILURE_CODE);
            assertThat(appliedLine(lines, success)).containsEntry(EVENT_NAME, SUCCESS)
                    .containsEntry(HEARING_ID, shared.toString()).containsEntry(TO, "SUCCESS")
                    .doesNotContainKey(FAILURE_CODE).doesNotContainKey(ERROR_TYPE);
            assertThat(appliedLine(lines, saveState207)).as("STATE 207 is mapped on a share only")
                    .containsEntry(HEARING_ID, allSharedOnSave.toString()).containsEntry(STEP, "save")
                    .containsEntry(FROM, IN_PROGRESS).containsEntry(TO, "TECHNICAL_FAILURE")
                    .containsEntry(FAILURE_CODE, "UNRECOGNISED_HEARING_ERROR").doesNotContainKey(ERROR_TYPE)
                    .doesNotContainKey(ERROR_CODE);
            assertThat(lines).map(Logging::everything).as("never the correlation id as received, a user or defendant id"
                    + " or free text").noneMatch(line -> received.stream().anyMatch(line::contains)
                    || line.contains(PipelineRows.USER.toString()) || line.contains(D1.toString())
                    || line.contains(FREE_TEXT));
            assertThat(jdbc.sql("SELECT failure_detail FROM bulk_resulting_hearing WHERE failure_detail IS NOT NULL")
                    .query(String.class).list()).as("failure details: the fixed keys only").hasSize(4)
                    .allSatisfy(detail -> assertThat(detail).matches(DETAIL));
            assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(".*")))).as("no hearing command (FR-026)")
                    .isEmpty();
        }

        @Test
        @DisplayName("FR-025: a withheld bulkId is logged as the batchRef, in the command reference too")
        void a_withheld_bulk_id_should_be_logged_as_the_batch_ref_in_every_field() {
            withheld();
            final UUID hearing = UUID.randomUUID();
            sentShare(hearing);
            final UUID success = UUID.randomUUID();
            final List<ILoggingEvent> lines;

            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                publish(success, SUCCESS, PipelineRows.shareId(hearing), savedPayload(hearing));
                await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(success).get("state")));
                lines = capture.quietEvents();
            }

            assertThat(appliedLine(lines, success)).containsEntry("batchRef", BATCH_REF.toString())
                    .containsEntry(HEARING_ID, hearing.toString()).containsEntry(STEP, "share").containsEntry(ATTEMPT, "1")
                    .containsEntry(COMMAND_REF, BATCH_REF + ":" + hearing + ":2026-12-01:1:share")
                    .containsEntry(FROM, IN_PROGRESS).containsEntry(TO, "SUCCESS").doesNotContainKey(BULK_ID);
            assertThat(lines).map(Logging::everything).noneMatch(line -> line.contains(PipelineRows.BULK.toString()));
            assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(".*")))).as("no hearing command (FR-026)")
                    .isEmpty();
        }
    }
}

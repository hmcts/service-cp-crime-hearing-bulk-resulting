package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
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
    private static final String COMMAND = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final Duration PATIENCE = Duration.ofSeconds(10);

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

    private int keptCount() {
        return jdbc.sql("SELECT count(*) FROM bulk_event_inbox").query(Integer.class).single();
    }

    private void waitingOn(final UUID hearing, final UUID defendant, final String confirmed) {
        PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "ATTENDANCE_SENT", "pending_defendant_id = '" + defendant
                + "', command_correlation_id = '" + attendanceId(hearing, defendant) + "', confirmed_defendant_ids = '"
                + confirmed + "', next_attempt_at = now() + interval '1 minute', attempts = 2, step_started_at = now()");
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
        await().atMost(PATIENCE).until(() -> keptCount() == 1);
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
    void a_share_answer_should_be_kept_waiting_for_its_rules_and_change_no_row() {
        final UUID hearing = UUID.randomUUID();
        PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "SHARE_SENT", "command_correlation_id = '"
                + PipelineRows.shareId(hearing) + "', share_correlation_ids = ARRAY['" + PipelineRows.shareId(hearing)
                + "'], next_attempt_at = now() + interval '1 minute'");
        final Object version = PipelineRows.read(jdbc, hearing).get("row_version");
        final UUID success = UUID.randomUUID();

        publish(success, "public.events.hearing.hearing-resulted-success", PipelineRows.shareId(hearing),
                savedPayload(hearing));

        await().atMost(PATIENCE).until(() -> keptCount() == 1 && "RULE_NOT_BUILT".equals(kept(success).get("reason")));
        assertThat(kept(success)).containsEntry("state", "RECEIVED");
        assertThat(jdbc.sql("SELECT failure_count FROM bulk_event_inbox WHERE event_id = :e").param("e", success)
                .query(Integer.class).single()).isZero();
        assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("row_version", version)
                .containsEntry("status", "IN_PROGRESS").containsEntry("step", "SHARE_SENT");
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
        final String otherDay = PipelineRows.BULK + ":" + hearing + ":2026-12-02:1:att:" + D1;

        publish(UUID.randomUUID(), ATTENDANCE, otherDay, ", \"hearingId\": \"" + hearing + "\", \"defendantId\": \""
                + D1 + "\"");
        jdbc.sql("UPDATE bulk_resulting SET status = 'REFUSED'").update();
        publish(UUID.randomUUID(), ATTENDANCE, attendanceId(hearing, D1), attendancePayload(hearing, D1.toString()));
        await().pollDelay(Duration.ofSeconds(1)).atMost(PATIENCE).until(() -> keptCount() == 0);
        jdbc.sql("UPDATE bulk_resulting SET status = 'IN_PROGRESS'").update();
        final UUID marker = UUID.randomUUID();
        publish(marker, ATTENDANCE, attendanceId(hearing, D1), attendancePayload(hearing, D1.toString()));

        await().atMost(PATIENCE).until(() -> keptCount() == 1);
        assertThat(kept(marker)).containsEntry("state", "APPLIED");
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
            assertThat(owner(hearing)).isEmpty();

            jdbc.sql("UPDATE bulk_resulting_hearing SET step = 'DRAFT_SENT', command_correlation_id = :id")
                    .param("id", PipelineRows.saveId(hearing)).update();
            jdbc.sql("UPDATE bulk_event_inbox SET next_apply_at = now()").update();
            sweep.run();

            assertThat(kept(early)).containsEntry("state", "APPLIED").containsEntry("reason", "CHANGED");
            assertThat(PipelineRows.read(jdbc, hearing)).containsEntry("step", "DRAFT_SAVED");
            assertThat(owner(hearing)).hasSize(1);
        }

        @Test
        void an_earlier_attempts_late_draft_saved_should_leave_the_later_attempts_save_waiting_and_record_no_ownership() {
            final UUID hearing = UUID.randomUUID();
            final String attemptTwoSave = PipelineRows.BULK + ":" + hearing + ":" + PipelineRows.DAY + ":2:save";
            waitingOnSave(hearing, "IN_PROGRESS", "attempt = 2, command_correlation_id = '" + attemptTwoSave + "'");
            final Map<String, Object> before = PipelineRows.read(jdbc, hearing);
            final UUID eventId = UUID.randomUUID();

            publish(eventId, SAVED, PipelineRows.saveId(hearing), savedPayload(hearing));

            await().atMost(PATIENCE).until(() -> keptCount() == 1 && "APPLIED".equals(kept(eventId).get("state")));
            assertThat(kept(eventId)).containsEntry("reason", "ROW_MOVED_ON");
            assertThat(PipelineRows.read(jdbc, hearing)).isEqualTo(before);
            assertThat(owner(hearing)).isEmpty();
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
}

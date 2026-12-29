package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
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
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.USER;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.TextMessage;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.config.OutcomeEventsConfiguration;
import uk.gov.hmcts.cp.bulkresulting.events.jms.HearingOutcomeListener;
import uk.gov.hmcts.cp.bulkresulting.events.port.TerminationPoints;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * The STATE "207" rule through the broker (005 FR-018; contracts/consumed-apis.md): the day's shared
 * results read as the batch's submitter with the exact media type and no correlation id, on the
 * pipeline's timeouts, under the kept event's read claim; each row of the outcome table; no read for a
 * final or ALL_TARGETS_SHARED_PENDING row. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.events.enabled=true", "spring.artemis.mode=embedded",
    "bulkresulting.events.sweep-interval=1h", "bulkresulting.pipeline.poll-interval=1h",
    "bulkresulting.pipeline.read-timeout=2s", "bulkresulting.pipeline.send-window=4s"})
class SharedReadIT {

    private static final String MANAGE = "public.hearing.manage-results-failed";
    private static final String SHARE_TYPE = "application/vnd.hearing.get-share-result-v2+json";
    private static final String DETAIL = "step=share;attempt=1;event=manage-results-failed";
    private static final String PARK = "ALL_TARGETS_SHARED_PENDING";
    private static final String BODY_MARKER = "SYNTHETIC-BODY-MARKER";
    private static final Duration PATIENCE = Duration.ofSeconds(10);
    private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    private static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000002");
    private static final UUID CLERK = UUID.fromString("99999999-9999-4999-8999-999999999991");
    /** The sharer on this batch's own lines, distinct from the submitter, who is recorded whatever a line names. */
    private static final UUID OWN_SHARER = UUID.fromString("99999999-9999-4999-8999-999999999993");
    private static final int SLOT = 3;
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final RecordingPause RECORDING_PAUSE = new RecordingPause();
    /** D1 with O1 under the first case, D2 with O2 under the second. */
    private static final String TWO_OFFENCES = """
            [{"caseId": "c0000000-0000-4000-8000-000000000001",
              "defendants": [{"defendantId": "%s", "offenceIds": ["%s"]}]},
             {"caseId": "c0000000-0000-4000-8000-000000000002",
              "defendants": [{"defendantId": "%s", "offenceIds": ["%s"]}]}]""".formatted(D1, O1, D2, O2);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions());

    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private ConnectionFactory connectionFactory;
    @Autowired
    private OutcomeEventsConfiguration.ScheduledSweep sweep;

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
        RECORDING_PAUSE.disarm();
        WIREMOCK.resetAll();
        PipelineRows.clear(jdbc);
        PipelineRows.batch(jdbc, "NOT_PRESENT");
    }

    private static String path(final UUID hearing) {
        return "/hearing-query-api/query/api/rest/hearing/hearings/" + hearing + "/2026-12-01/share-results";
    }

    private void publish207(final UUID eventId, final UUID hearing) {
        final JmsTemplate jms = new JmsTemplate(connectionFactory);
        jms.setPubSubDomain(true);
        jms.send(HearingOutcomeListener.DESTINATION, session -> {
            final TextMessage message = session.createTextMessage("""
                    {"_metadata": {"id": "%s", "name": "%s", "correlation": {"client": "%s"}},
                     "hearingId": "%s", "error": {"type": "STATE", "code": "207",
                     "reason": "Synthetic free text"}, "info": {"hearingDay": "2026-12-01"}}"""
                    .formatted(eventId, MANAGE, PipelineRows.shareId(hearing), hearing));
            message.setStringProperty("CPPNAME", MANAGE);
            return message;
        });
    }

    /** A row whose attempt-1 share is recorded as sent, read with two offences; an IN_PROGRESS one holds a slot. */
    private void sentShare(final UUID hearing, final String status, final String extra) {
        final String share = PipelineRows.shareId(hearing);
        PipelineRows.row(jdbc, hearing, status, "SHARE_SENT", "command_correlation_id = '" + share
                + "', share_correlation_ids = ARRAY['" + share + "'], confirmed_defendant_ids = '{" + D1 + "," + D2
                + "}', read_targets = CAST('" + TWO_OFFENCES + "' AS jsonb), version_read = 3, "
                + "next_attempt_at = now() + interval '1 minute'" + extra);
        if (IN_PROGRESS.equals(status)) {
            jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :s")
                    .param("b", BULK).param("h", hearing).param("s", SLOT).update();
            jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :s WHERE hearing_id = :h").param("s", SLOT)
                    .param("h", hearing).update();
        }
    }

    private static void answers(final UUID hearing, final String body) {
        WIREMOCK.stubFor(get(urlPathEqualTo(path(hearing))).willReturn(okJson(body)));
    }

    private static String line(final UUID lineId, final UUID offence, final UUID sharer) {
        return """
                {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "2026-12-01",
                 "delegatedPowers": {"userId": "%s"}}""".formatted(lineId, offence, sharer);
    }

    private static String lines(final String... lines) {
        return "{\"resultLines\": [" + String.join(", ", lines) + "]}";
    }

    private static String thisBatchs(final UUID hearing, final UUID offence) {
        return line(ResultLineIds.lineId(BULK, hearing, offence, 0), offence, OWN_SHARER);
    }

    private static String others(final UUID offence) {
        return line(UUID.randomUUID(), offence, CLERK);
    }

    private Map<String, Object> kept(final UUID eventId) {
        return jdbc.sql("""
                        SELECT state, reason, read_claim_token IS NOT NULL AS claimed,
                               next_apply_at > now() + interval '30 seconds' AS held
                        FROM bulk_event_inbox WHERE event_id = :e""")
                .param("e", eventId).query().singleRow();
    }

    private void applied(final UUID eventId, final String reason) {
        await().atMost(PATIENCE).until(() -> jdbc.sql("SELECT count(*) FROM bulk_event_inbox WHERE event_id = :e")
                .param("e", eventId).query(Integer.class).single() == 1 && "APPLIED".equals(kept(eventId).get("state")));
        assertThat(kept(eventId)).containsEntry("reason", reason).containsEntry("claimed", false);
    }

    private Map<String, Object> row(final UUID hearing) {
        return jdbc.sql("""
                        SELECT status, failure_code, failure_detail, shared_by, inflight_slot, row_version,
                               shared_at = TIMESTAMP '2026-12-01 00:00' AT TIME ZONE 'Europe/London' AS shared_day,
                               claim_token IS NULL AS unclaimed, next_attempt_at IS NULL AS not_due
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    private String batch() {
        return jdbc.sql("SELECT status || ':' || done_count || ':' || failed_count FROM bulk_resulting "
                + "WHERE bulk_id = :b").param("b", BULK).query(String.class).single();
    }

    private static void readOnceAsTheSubmitter(final UUID hearing) {
        WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(path(hearing)))
                .withHeader("Accept", equalTo(SHARE_TYPE))
                .withHeader("CJSCPPUID", equalTo(USER.toString()))
                .withoutHeader("CPPCLIENTCORRELATIONID"));
        WIREMOCK.verify(1, getRequestedFor(urlPathMatching(".*")));
        assertThat(WIREMOCK.findAll(postRequestedFor(urlPathMatching(".*")))).as("no hearing command").isEmpty();
    }

    private UUID apply207(final UUID hearing, final String reason) {
        final UUID eventId = UUID.randomUUID();
        publish207(eventId, hearing);
        applied(eventId, reason);
        return eventId;
    }

    @Test
    void a_day_shared_with_this_batchs_lines_only_should_make_the_row_success() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        answers(hearing, lines(thisBatchs(hearing, O1), thisBatchs(hearing, O2)));

        apply207(hearing, "CHANGED");

        readOnceAsTheSubmitter(hearing);
        assertThat(row(hearing)).containsEntry("status", "SUCCESS").containsEntry("failure_code", null)
                .containsEntry("failure_detail", null).containsEntry("shared_by", USER)
                .containsEntry("shared_day", true).containsEntry("inflight_slot", null).containsEntry("unclaimed", true).containsEntry("not_due", true);
        assertThat(batch()).isEqualTo("COMPLETED:1:0");
    }

    @Test
    void a_day_shared_with_this_batchs_lines_mixed_with_another_batchs_should_make_the_row_success() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        final String anotherBatchs = line(ResultLineIds.lineId(UUID.randomUUID(), hearing, O1, 0), O1, CLERK);
        answers(hearing, lines(anotherBatchs, thisBatchs(hearing, O1), others(O2)));

        apply207(hearing, "CHANGED");

        readOnceAsTheSubmitter(hearing);
        assertThat(row(hearing)).containsEntry("status", "SUCCESS").as("the submitter, not the sharer any line names")
                .containsEntry("shared_by", USER).containsEntry("shared_day", true);
    }

    @Test
    void a_day_shared_with_this_batchs_line_dated_before_another_sharers_should_record_this_batchs_day() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        answers(hearing, lines("""
                {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "2026-11-30",
                 "delegatedPowers": {"userId": "%s"}}""".formatted(ResultLineIds.lineId(BULK, hearing, O1, 0), O1,
                OWN_SHARER), others(O2)));

        apply207(hearing, "CHANGED");

        assertThat(jdbc.sql("""
                        SELECT status, shared_by,
                               shared_at = TIMESTAMP '2026-11-30 00:00' AT TIME ZONE 'Europe/London' AS own_day
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""").param("h", hearing).query().singleRow())
                .as("the start of this batch's own latest shared day, not another sharer's later one")
                .containsEntry("status", "SUCCESS").containsEntry("shared_by", USER).containsEntry("own_day", true);
    }

    @Test
    void a_day_shared_with_this_batchs_lines_naming_no_sharer_should_record_the_submitter() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        answers(hearing, lines("""
                {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "2026-12-01"}"""
                .formatted(ResultLineIds.lineId(BULK, hearing, O1, 0), O1), thisBatchs(hearing, O2)));

        apply207(hearing, "CHANGED");

        assertThat(row(hearing)).containsEntry("status", "SUCCESS").containsEntry("shared_by", USER)
                .containsEntry("shared_day", true);
    }

    @Test
    void a_day_shared_by_another_batch_only_should_be_shared_elsewhere_with_the_sharer_and_the_day() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        answers(hearing, lines(line(ResultLineIds.lineId(UUID.randomUUID(), hearing, O1, 0), O1, CLERK),
                others(O2)));

        apply207(hearing, "CHANGED");

        readOnceAsTheSubmitter(hearing);
        assertThat(row(hearing)).containsEntry("status", "SHARED_ELSEWHERE").containsEntry("failure_code", null)
                .containsEntry("failure_detail", null).containsEntry("shared_by", CLERK)
                .containsEntry("shared_day", true).containsEntry("inflight_slot", null);
        assertThat(batch()).isEqualTo("COMPLETED:1:0");
    }

    @Test
    void a_day_shared_on_only_some_offences_should_park_the_row_all_targets_shared() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        answers(hearing, lines(thisBatchs(hearing, O1)));

        apply207(hearing, "CHANGED");

        readOnceAsTheSubmitter(hearing);
        assertThat(row(hearing)).containsEntry("status", "UNCONFIRMED").containsEntry("failure_code", PARK)
                .containsEntry("failure_detail", DETAIL).containsEntry("inflight_slot", null)
                .containsEntry("not_due", true);
        assertThat(batch()).isEqualTo("IN_PROGRESS:0:0");
    }

    @Test
    void a_day_not_yet_shown_shared_should_park_the_row_all_targets_shared() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        answers(hearing, lines());

        apply207(hearing, "CHANGED");

        readOnceAsTheSubmitter(hearing);
        assertThat(row(hearing)).containsEntry("status", "UNCONFIRMED").containsEntry("failure_code", PARK)
                .containsEntry("failure_detail", DETAIL);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "401, NOT_ELIGIBLE, NOT_PERMITTED, FAILED:0:1",
        "403, NOT_ELIGIBLE, NOT_PERMITTED, FAILED:0:1",
        "400, TECHNICAL_FAILURE, REQUEST_REJECTED, FAILED:0:1",
        "404, TECHNICAL_FAILURE, REQUEST_REJECTED, FAILED:0:1",
        "409, TECHNICAL_FAILURE, REQUEST_REJECTED, FAILED:0:1",
        "415, TECHNICAL_FAILURE, REQUEST_REJECTED, FAILED:0:1",
        "422, TECHNICAL_FAILURE, REQUEST_REJECTED, FAILED:0:1",
        "408, UNCONFIRMED, ALL_TARGETS_SHARED_PENDING, IN_PROGRESS:0:0",
        "429, UNCONFIRMED, ALL_TARGETS_SHARED_PENDING, IN_PROGRESS:0:0",
        "500, UNCONFIRMED, ALL_TARGETS_SHARED_PENDING, IN_PROGRESS:0:0",
        "503, UNCONFIRMED, ALL_TARGETS_SHARED_PENDING, IN_PROGRESS:0:0"})
    void a_failed_read_should_end_as_the_outcome_table_maps_its_status(final int status, final String rowStatus,
                                                                      final String failureCode, final String batch) {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        WIREMOCK.stubFor(get(urlPathEqualTo(path(hearing))).willReturn(aResponse().withStatus(status)
                .withBody(BODY_MARKER)));

        apply207(hearing, "CHANGED");

        readOnceAsTheSubmitter(hearing);
        assertThat(row(hearing)).containsEntry("status", rowStatus).containsEntry("failure_code", failureCode)
                .containsEntry("failure_detail", DETAIL + ";dependency=hearing;status=" + status)
                .containsEntry("inflight_slot", null);
        assertThat(batch()).isEqualTo(batch);
    }

    @Test
    void an_unreadable_2xx_should_park_the_row_all_targets_shared() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        WIREMOCK.stubFor(get(urlPathEqualTo(path(hearing))).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", SHARE_TYPE).withBody("not json")));

        apply207(hearing, "CHANGED");

        readOnceAsTheSubmitter(hearing);
        assertThat(row(hearing)).containsEntry("status", "UNCONFIRMED").containsEntry("failure_code", PARK)
                .containsEntry("failure_detail", DETAIL + ";dependency=hearing;kind=unreadable");
    }

    // 006 T013a/T013b (dev team decision, 23 Dec 2026, F1): a missing or null resultLines is an unreadable
    // answer, never "not shared"; the applier parks the row as it parks any unreadable 2xx.
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"{}", "{\"resultLines\": null}"})
    void a_share_answer_with_no_result_lines_should_park_the_row_all_targets_shared_as_unreadable(final String body) {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        answers(hearing, body);

        apply207(hearing, "CHANGED");

        readOnceAsTheSubmitter(hearing);
        assertThat(row(hearing)).containsEntry("status", "UNCONFIRMED").containsEntry("failure_code", PARK)
                .containsEntry("failure_detail", DETAIL + ";dependency=hearing;kind=unreadable");
    }

    // A sharedDate that is not exactly yyyy-MM-dd is an unreadable answer too, though the lines are this batch's.
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"2026-12-01garbage", "2026-12-01T09:00:00Z"})
    void a_malformed_shared_date_should_park_the_row_all_targets_shared_as_unreadable(final String date) {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        answers(hearing, lines(thisBatchs(hearing, O1), thisBatchs(hearing, O2).replace("2026-12-01", date)));

        apply207(hearing, "CHANGED");

        readOnceAsTheSubmitter(hearing);
        assertThat(row(hearing)).containsEntry("status", "UNCONFIRMED").containsEntry("failure_code", PARK)
                .containsEntry("failure_detail", DETAIL + ";dependency=hearing;kind=unreadable");
    }

    @Test
    void a_read_timeout_should_park_the_row_all_targets_shared() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        WIREMOCK.stubFor(get(urlPathEqualTo(path(hearing))).willReturn(okJson(lines()).withFixedDelay(3_000)));

        apply207(hearing, "CHANGED");

        assertThat(row(hearing)).containsEntry("status", "UNCONFIRMED").containsEntry("failure_code", PARK)
                .containsEntry("failure_detail", DETAIL + ";dependency=hearing;kind=timeout");
    }

    @Test
    void a_reset_connection_should_park_the_row_all_targets_shared() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        WIREMOCK.stubFor(get(urlPathEqualTo(path(hearing))).willReturn(aResponse()
                .withFault(Fault.CONNECTION_RESET_BY_PEER)));

        apply207(hearing, "CHANGED");

        readOnceAsTheSubmitter(hearing);
        assertThat(row(hearing)).containsEntry("status", "UNCONFIRMED").containsEntry("failure_code", PARK)
                .containsEntry("failure_detail", DETAIL + ";dependency=hearing;kind=reset");
    }

    @Test
    void a_207_on_a_final_row_should_change_nothing_and_make_no_read() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, "NOT_SHARED", ", failure_code = 'SYNTHETIC_CODE'");
        final Object version = row(hearing).get("row_version");

        apply207(hearing, "ROW_FINAL");

        assertThat(WIREMOCK.getAllServeEvents()).as("no read").isEmpty();
        assertThat(row(hearing)).containsEntry("status", "NOT_SHARED").containsEntry("row_version", version);
    }

    @Test
    void a_207_on_a_row_parked_all_targets_shared_should_change_nothing_and_make_no_read() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, "UNCONFIRMED", ", failure_code = '" + PARK + "'");
        final Object version = row(hearing).get("row_version");

        apply207(hearing, "ROW_PARKED");

        assertThat(WIREMOCK.getAllServeEvents()).as("no read").isEmpty();
        assertThat(row(hearing)).containsEntry("failure_code", PARK).containsEntry("row_version", version);
    }

    @Test
    void a_207_on_a_conflict_pending_park_should_read_and_settle_it() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, "UNCONFIRMED", ", failure_code = 'CONFLICT_PENDING', failure_detail = '" + DETAIL + "'");
        answers(hearing, lines(thisBatchs(hearing, O1), thisBatchs(hearing, O2)));

        apply207(hearing, "CHANGED");

        readOnceAsTheSubmitter(hearing);
        assertThat(row(hearing)).containsEntry("status", "SUCCESS").containsEntry("failure_code", null)
                .containsEntry("shared_by", USER).containsEntry("shared_day", true);
    }

    @Test
    void the_read_should_be_made_once_under_the_claim_and_a_row_changed_during_the_read_judged_with_the_same_answer() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        WIREMOCK.stubFor(get(urlPathEqualTo(path(hearing))).willReturn(okJson(lines(thisBatchs(hearing, O1),
                thisBatchs(hearing, O2))).withFixedDelay(1_500)));
        final int before = (Integer) row(hearing).get("row_version");
        final UUID eventId = UUID.randomUUID();

        publish207(eventId, hearing);
        await().atMost(PATIENCE).until(() -> jdbc.sql("SELECT count(*) FROM bulk_event_inbox").query(Integer.class)
                .single() == 1 && Boolean.TRUE.equals(kept(eventId).get("claimed")));
        assertThat(kept(eventId)).containsEntry("state", "RECEIVED").containsEntry("reason", "READ_CLAIMED")
                .containsEntry("held", true);
        jdbc.sql("UPDATE bulk_resulting_hearing SET row_version = row_version + 1 WHERE hearing_id = :h")
                .param("h", hearing).update();
        sweep.run();

        applied(eventId, "CHANGED");
        readOnceAsTheSubmitter(hearing);
        assertThat(row(hearing)).containsEntry("status", "SUCCESS").containsEntry("row_version", before + 2)
                .containsEntry("shared_by", USER).containsEntry("shared_day", true);
    }

    /**
     * The row moved inside the recording's own transaction, after its row version was read and before
     * the hearing-row compare-and-set: the compare-and-set is lost, the transaction rolled back with the
     * claim still held, and the event recorded again with the same answer and no second read.
     */
    @Test
    void a_row_moved_inside_the_recording_should_lose_the_compare_and_set_and_be_recorded_again_with_the_same_answer()
            throws Exception {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        answers(hearing, lines(thisBatchs(hearing, O1), thisBatchs(hearing, O2)));
        final int before = (Integer) row(hearing).get("row_version");
        final UUID eventId = UUID.randomUUID();
        RECORDING_PAUSE.arm();
        try {
            publish207(eventId, hearing);
            assertThat(RECORDING_PAUSE.pointReached.await(PATIENCE.toSeconds(), TimeUnit.SECONDS)).isTrue();
            assertThat(kept(eventId)).containsEntry("state", "RECEIVED").containsEntry("reason", "READ_CLAIMED");
            jdbc.sql("UPDATE bulk_resulting_hearing SET row_version = row_version + 1 WHERE hearing_id = :h")
                    .param("h", hearing).update();
        } finally {
            RECORDING_PAUSE.released.countDown();
        }

        applied(eventId, "CHANGED");
        readOnceAsTheSubmitter(hearing);
        assertThat(RECORDING_PAUSE.recordings).as("the lost recording and the one that committed").hasValue(2);
        assertThat(row(hearing)).containsEntry("status", "SUCCESS").containsEntry("row_version", before + 2)
                .containsEntry("shared_by", USER).containsEntry("shared_day", true);
        assertThat(batch()).startsWith("COMPLETED");
    }

    @Test
    void a_failed_read_should_be_logged_once_without_its_body_or_the_submitter() {
        final UUID hearing = UUID.randomUUID();
        sentShare(hearing, IN_PROGRESS, "");
        WIREMOCK.stubFor(get(urlPathEqualTo(path(hearing))).willReturn(aResponse().withStatus(503)
                .withBody(BODY_MARKER)));
        final UUID eventId = UUID.randomUUID();

        final List<String> logged = CapturedLogs.during(() -> {
            publish207(eventId, hearing);
            applied(eventId, "CHANGED");
            return null;
        });

        assertThat(logged.stream().filter(line -> line.contains("Dependency hearing query failed")))
                .hasSize(1).allMatch(line -> line.contains("503"));
        assertThat(logged).noneMatch(line -> line.contains(BODY_MARKER))
                .noneMatch(line -> line.contains(USER.toString()))
                .noneMatch(line -> line.contains(PipelineRows.shareId(hearing)));
    }

    /** Supplies the pausing termination points to the suite's context. */
    @TestConfiguration
    static class RecordingPauseConfiguration {

        @Bean
        TerminationPoints terminationPoints() {
            return RECORDING_PAUSE;
        }
    }

    /** Pauses the first recording reached once armed, after its row read and before its compare-and-set. */
    private static final class RecordingPause implements TerminationPoints {

        private final AtomicBoolean armed = new AtomicBoolean();
        private final AtomicInteger recordings = new AtomicInteger();
        private volatile CountDownLatch pointReached = new CountDownLatch(1);
        private volatile CountDownLatch released = new CountDownLatch(0);

        void arm() {
            pointReached = new CountDownLatch(1);
            released = new CountDownLatch(1);
            recordings.set(0);
            armed.set(true);
        }

        void disarm() {
            armed.set(false);
            released.countDown();
        }

        @Override
        public void reached(final Point point) {
            if (point == Point.BEFORE_RECORDING_COMPARE_AND_SET) {
                recordings.incrementAndGet();
                if (armed.compareAndSet(true, false)) {
                    pointReached.countDown();
                    try {
                        released.await(PATIENCE.toSeconds(), TimeUnit.SECONDS);
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
    }
}

package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.USER;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.github.tomakehurst.wiremock.WireMockServer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.pipeline.DueBatch;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 004 User Story 3 scenario 7 (FR-026a; plan.md, Template pass): a batch whose stored template has
 * broken links, accepted under template check mode {@code log-only} or {@code off}, has each due
 * PENDING row moved to TECHNICAL_FAILURE (TEMPLATE_LINK) first in the poll, with no claim, no slot and
 * no call, even while every slot is held; the batch is rolled up; and the claim never takes a row of
 * such a batch. Through the poller and the row store, with dispatch {@code unguarded} and the CP
 * context APIs stubbed by WireMock. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.pipeline.dispatch=unguarded", "bulkresulting.pipeline.poll-interval=1h"})
class TemplatePassIT {

    /** hearing's read, unavailable throughout, so a claimed row backs off with no command. */
    private static final String HEARING_READ = "/hearing-query-api/query/api/rest/hearing/hearings/.*";
    private static final UUID SOUND = UUID.fromString("b0000000-0000-4000-8000-0000000000a1");
    private static final UUID HOLDERS = UUID.fromString("b0000000-0000-4000-8000-0000000000c1");
    private static final String A = "aaaaaaaa-aaaa-4aaa-8aaa-000000000001";
    private static final String B = "aaaaaaaa-aaaa-4aaa-8aaa-000000000002";
    private static final String C = "aaaaaaaa-aaaa-4aaa-8aaa-000000000003";
    private static final String UNKNOWN = "aaaaaaaa-aaaa-4aaa-8aaa-000000000009";
    private static final String SOUND_TEMPLATE = """
            [{"lineId": "%s", "childLineIds": ["%s"], "shortCode": "WDN", "prompts": []},
             {"lineId": "%s", "childLineIds": [], "shortCode": "NBWT", "prompts": []}]""".formatted(A, B, B);
    private static final String UNKNOWN_CHILD = """
            [{"lineId": "%s", "childLineIds": ["%s"], "shortCode": "WDN", "prompts": []}]""".formatted(A, UNKNOWN);
    private static final String TEMPLATE_LINK = "TEMPLATE_LINK";
    private static final String STATUS = "status";
    private static final String PENDING = "PENDING";
    private static final String FAILURE_CODE = "failure_code";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions());

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PipelinePoller poller;

    @Autowired
    private HearingRows hearingRows;

    @Value("${bulkresulting.pipeline.workers}")
    private int workers;

    /**
     * The pass keeps each batch's answer for the context's life, so every test, and every case of a
     * parameterised one, seeds its broken batch under a new bulkId.
     */
    private final UUID broken = UUID.randomUUID();
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private final UUID notDue = UUID.randomUUID();
    private final UUID notTaken = UUID.randomUUID();
    private final UUID soundRow = UUID.randomUUID();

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

    /** The broken batch's due rows, a row not yet due and a NOT_TAKEN row; a sound batch's due row. */
    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
        WIREMOCK.stubFor(get(urlPathMatching(HEARING_READ)).willReturn(aResponse().withStatus(503)));
        PipelineRows.clear(jdbc);
        batch(SOUND, SOUND_TEMPLATE, "enforce", "now() - interval '1 hour'");
        insert(SOUND, soundRow, PENDING, "now() - interval '2 seconds'", "");
    }

    private void brokenBatch(final String template, final String mode) {
        batch(broken, template, mode, "now() - interval '2 hours'");
        insert(broken, first, PENDING, "now() - interval '1 second'", "");
        insert(broken, second, PENDING, "now() - interval '1 second'", "");
        insert(broken, notDue, PENDING, "now() + interval '1 hour'", "");
        insert(broken, notTaken, "NOT_TAKEN", "NULL", "");
    }

    private void batch(final UUID bulkId, final String template, final String mode, final String createdAt) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, status, hearing_count,
                                                    template_validation_mode, created_at)
                        VALUES (:b, :u, 'hash', '11111111-1111-4111-8111-111111111111', DATE '2026-12-01',
                                DATE '2026-12-01', CAST(:t AS jsonb), 'NOT_PRESENT', 'IN_PROGRESS', 1, :m,
                        """ + createdAt + ")")
                .param("b", bulkId).param("u", USER).param("t", template).param("m", mode).update();
    }

    private void insert(final UUID bulkId, final UUID hearingId, final String status, final String due,
                        final String extra) {
        jdbc.sql("INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, next_attempt_at, updated_at) "
                        + "VALUES (:b, :h, :s, " + due + ", now() - interval '1 day')")
                .param("b", bulkId).param("h", hearingId).param("s", status).update();
        if (!extra.isEmpty()) {
            jdbc.sql("UPDATE bulk_resulting_hearing SET " + extra + " WHERE hearing_id = :h").param("h", hearingId)
                    .update();
        }
    }

    /** Every slot held by another batch's rows, waiting for an outcome, not due. */
    private void holdEverySlot() {
        batch(HOLDERS, "[]", "enforce", "now() - interval '3 hours'");
        for (final Integer slot : jdbc.sql("SELECT token_id FROM bulk_inflight ORDER BY token_id")
                .query(Integer.class).list()) {
            final UUID holder = UUID.randomUUID();
            insert(HOLDERS, holder, "IN_PROGRESS", "now() + interval '1 hour'", "attempt = 1, step_started_at = now()");
            jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :t")
                    .param("b", HOLDERS).param("h", holder).param("t", slot).update();
            jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :t WHERE hearing_id = :h")
                    .param("t", slot).param("h", holder).update();
        }
    }

    private Map<String, Object> row(final UUID hearing) {
        return jdbc.sql("""
                        SELECT status, step, failure_code, failure_detail, inflight_slot, attempt, row_version,
                               claim_token IS NULL AS unclaimed, next_attempt_at IS NULL AS not_due,
                               updated_at > now() - interval '1 minute' AS updated
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    private String batchCounts(final UUID bulkId) {
        return jdbc.sql("""
                        SELECT status || ':' || hearing_count || ':' || done_count || ':' || failed_count || ':'
                               || not_taken_count FROM bulk_resulting WHERE bulk_id = :b""")
                .param("b", bulkId).query(String.class).single();
    }

    private List<String> slots() {
        return jdbc.sql("SELECT row_to_json(s)::text FROM bulk_inflight s ORDER BY token_id").query(String.class).list();
    }

    private void failedTemplateLink(final UUID hearing) {
        assertThat(row(hearing)).as("TECHNICAL_FAILURE (TEMPLATE_LINK), never claimed, no slot")
                .containsEntry(STATUS, "TECHNICAL_FAILURE").containsEntry(FAILURE_CODE, TEMPLATE_LINK)
                .containsEntry("failure_detail", null).containsEntry("step", null).containsEntry("attempt", 0)
                .containsEntry("inflight_slot", null).containsEntry("unclaimed", true).containsEntry("not_due", true)
                .containsEntry("updated", true).containsEntry("row_version", 1);
    }

    private void untouched(final UUID hearing, final String status) {
        assertThat(row(hearing)).as("untouched").containsEntry(STATUS, status).containsEntry(FAILURE_CODE, null)
                .containsEntry("attempt", 0).containsEntry("row_version", 0).containsEntry("updated", false)
                .containsEntry("inflight_slot", null);
    }

    private static void noCall() {
        assertThat(WIREMOCK.getAllServeEvents()).as("no call to any CP context API").isEmpty();
    }

    @Nested
    @DisplayName("Every slot held (US3 scenario 7)")
    class EverySlotHeld {

        @ParameterizedTest(name = "{0}, {1}")
        @CsvSource(delimiter = '|', value = {
            "log-only | unknown child",
            "off      | duplicate id",
            "log-only | two parents",
            "off      | cycle"
        })
        void each_due_row_of_a_batch_with_broken_links_should_fail_TEMPLATE_LINK_with_no_slot_claim_or_call(
                final String mode, final String fault) {
            holdEverySlot();
            final List<String> slotsBefore = slots();
            brokenBatch(broken(fault), mode);

            poller.poll();

            failedTemplateLink(first);
            failedTemplateLink(second);
            untouched(notDue, PENDING);
            untouched(notTaken, "NOT_TAKEN");
            untouched(soundRow, PENDING);
            assertThat(batchCounts(broken)).as("rolled up, a row still open").isEqualTo("IN_PROGRESS:4:0:2:1");
            assertThat(slots()).as("every slot still held by the other batch").isEqualTo(slotsBefore);
            noCall();
        }

        private String broken(final String fault) {
            return switch (fault) {
                case "unknown child" -> UNKNOWN_CHILD;
                case "duplicate id" -> """
                        [{"lineId": "%s", "childLineIds": []}, {"lineId": "%s", "childLineIds": []}]"""
                        .formatted(A, A);
                case "two parents" -> """
                        [{"lineId": "%1$s", "childLineIds": ["%3$s"]}, {"lineId": "%2$s", "childLineIds": ["%3$s"]},
                         {"lineId": "%3$s", "childLineIds": []}]""".formatted(A, B, C);
                default -> """
                        [{"lineId": "%1$s", "childLineIds": ["%2$s"]}, {"lineId": "%2$s", "childLineIds": ["%1$s"]}]"""
                        .formatted(A, B);
            };
        }

        @Test
        void a_broken_batch_behind_more_than_workers_batches_judged_intact_and_waiting_should_still_fail_TEMPLATE_LINK() {
            holdEverySlot();
            final List<UUID> waiting = new ArrayList<>();
            for (int i = 0; i <= workers; i++) {
                final UUID intact = UUID.randomUUID();
                batch(intact, SOUND_TEMPLATE, "enforce", "now() - interval '150 minutes'");
                final UUID row = UUID.randomUUID();
                insert(intact, row, PENDING, "now() - interval '1 minute'", "");
                waiting.add(row);
            }
            poller.poll();
            brokenBatch(UNKNOWN_CHILD, "log-only");

            poller.poll();

            failedTemplateLink(first);
            failedTemplateLink(second);
            waiting.forEach(row -> untouched(row, PENDING));
            noCall();
        }

        @Test
        void the_last_open_rows_failing_should_settle_the_batch_failed() {
            holdEverySlot();
            brokenBatch(UNKNOWN_CHILD, "off");
            jdbc.sql("DELETE FROM bulk_resulting_hearing WHERE hearing_id = :h").param("h", notDue).update();

            poller.poll();

            assertThat(batchCounts(broken)).isEqualTo("FAILED:3:0:2:1");
            noCall();
        }

        @Test
        void a_row_under_a_live_claim_should_be_left_to_the_next_pass() {
            holdEverySlot();
            brokenBatch(UNKNOWN_CHILD, "log-only");
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing
                               SET claim_owner = 'another-instance', claim_token = gen_random_uuid(),
                                   claim_expires_at = now() + interval '1 minute',
                                   claim_deadline_at = now() + interval '30 seconds'
                             WHERE hearing_id = :h""").param("h", second).update();

            poller.poll();

            failedTemplateLink(first);
            assertThat(row(second)).as("left under its live claim").containsEntry(STATUS, PENDING)
                    .containsEntry(FAILURE_CODE, null).containsEntry("unclaimed", false);

            jdbc.sql("""
                            UPDATE bulk_resulting_hearing
                               SET claim_expires_at = now() - interval '1 second',
                                   claim_deadline_at = now() - interval '2 seconds'
                             WHERE hearing_id = :h""").param("h", second).update();
            poller.poll();

            assertThat(row(second)).as("taken by the next pass once the claim expired")
                    .containsEntry(STATUS, "TECHNICAL_FAILURE").containsEntry(FAILURE_CODE, TEMPLATE_LINK)
                    .containsEntry("unclaimed", true).containsEntry("inflight_slot", null);
            noCall();
        }
    }

    @Nested
    @DisplayName("Slots free: the claim skips a batch judged broken (plan.md, Template pass)")
    class SlotsFree {

        @Test
        void a_due_row_of_a_broken_batch_should_fail_TEMPLATE_LINK_and_take_no_slot() {
            brokenBatch(UNKNOWN_CHILD, "log-only");
            jdbc.sql("DELETE FROM bulk_resulting_hearing WHERE hearing_id = :h").param("h", soundRow).update();

            poller.poll();

            failedTemplateLink(first);
            failedTemplateLink(second);
            assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL")
                    .query(Integer.class).single()).as("no slot taken").isZero();
            noCall();
        }

        @Test
        void a_row_of_a_broken_batch_locked_meanwhile_should_be_left_unclaimed_and_moved_by_a_later_pass()
                throws SQLException {
            brokenBatch(UNKNOWN_CHILD, "off");
            jdbc.sql("DELETE FROM bulk_resulting_hearing WHERE hearing_id = :h").param("h", soundRow).update();
            try (Connection other = dataSource.getConnection()) {
                other.setAutoCommit(false);
                try (PreparedStatement lock = other.prepareStatement(
                        "SELECT hearing_id FROM bulk_resulting_hearing WHERE hearing_id = ? FOR UPDATE")) {
                    lock.setObject(1, second);
                    lock.executeQuery().close();
                }

                poller.poll();

                failedTemplateLink(first);
                other.rollback();
            }
            assertThat(row(second)).as("skipped while locked, and never claimed").containsEntry(STATUS, PENDING)
                    .containsEntry("unclaimed", true).containsEntry("inflight_slot", null);

            poller.poll();

            failedTemplateLink(second);
            noCall();
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource(delimiter = '|', value = {
            "a link that is a number    | [{\"lineId\": null, \"childLineIds\": [7]}]",
            "a line id that is a number | [{\"lineId\": 7, \"childLineIds\": []}]",
            "a link that is not a UUID  | [{\"lineId\": null, \"childLineIds\": [\"line-1\"]}]",
            "a template that is an object of lines | {\"first\": {\"lineId\": null, \"childLineIds\": []}}",
            "a template that is a string | \"lines\"",
            "a template that is a number | 7",
            "a template that is null | null",
            "a template that is true | true",
            "a line that is not an object | [7]",
            "a link list that is a string | [{\"lineId\": null, \"childLineIds\": \"line-1\"}]",
            "a link list that is an object | [{\"lineId\": null, \"childLineIds\": {\"a\": \"%s\"}}]"
        })
        void a_stored_template_that_cannot_be_read_should_leave_its_batch_unclaimed_and_unchanged_and_others_claimed(
                final String fault, final String template) {
            batch(broken, template.formatted(A), "off", "now() - interval '2 hours'");
            insert(broken, first, PENDING, "now() - interval '1 minute'", "");
            insert(broken, second, PENDING, "now() - interval '1 minute'", "");
            final List<ILoggingEvent> lines;

            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                assertThatCode(poller::poll).as("a store fault kept to its batch").doesNotThrowAnyException();
                assertThatCode(poller::poll).as("and on the next poll").doesNotThrowAnyException();
                lines = capture.quietEvents();
            }

            untouched(first, PENDING);
            untouched(second, PENDING);
            assertThat(lines.stream().filter(line -> line.getLevel() == Level.ERROR)
                    .map(ILoggingEvent::getFormattedMessage))
                    .as("judged unreadable by the template pass, once, so the claim never meets its rows")
                    .containsExactly("Stored template unreadable: batch=" + broken + "; its PENDING rows are not claimed");
            assertThat(row(soundRow)).as("the sound batch's row still claimed")
                    .containsEntry(STATUS, "IN_PROGRESS").doesNotContainEntry("inflight_slot", null);
        }

        @Test
        void a_due_row_of_a_batch_whose_links_hold_should_be_claimed_with_a_slot() {
            poller.poll();

            assertThat(row(soundRow)).as("claimed and read: hearing unavailable, so it backs off")
                    .containsEntry(STATUS, "IN_PROGRESS").containsEntry("attempt", 1).containsEntry(FAILURE_CODE, null)
                    .doesNotContainEntry("inflight_slot", null);
        }
    }

    @Nested
    @DisplayName("A template changed after a claim: only that row fails (FR-026a)")
    class ChangedAfterClaim {

        @ParameterizedTest(name = "{0}")
        @CsvSource(delimiter = '|', value = {
            "an object of lines | {\"first\": {\"lineId\": null, \"childLineIds\": []}}",
            "a string           | \"lines\"",
            "a number           | 7",
            "null               | null",
            "true               | true",
            "a line not an object | [7]",
            "a link list a string | [{\"lineId\": null, \"childLineIds\": \"lines\"}]"
        })
        void an_in_progress_row_whose_template_is_no_longer_an_array_should_fail_only_that_row_not_the_claim(
                final String fault, final String template) {
            batch(broken, SOUND_TEMPLATE, "off", "now() - interval '2 hours'");
            insert(broken, first, "IN_PROGRESS", "now() - interval '1 minute'", "attempt = 1, step_started_at = now()");
            final Integer slot = jdbc.sql("SELECT min(token_id) FROM bulk_inflight").query(Integer.class).single();
            jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :t")
                    .param("b", broken).param("h", first).param("t", slot).update();
            jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :t WHERE hearing_id = :h")
                    .param("t", slot).param("h", first).update();
            jdbc.sql("UPDATE bulk_resulting SET template = CAST(:t AS jsonb) WHERE bulk_id = :b")
                    .param("t", template).param("b", broken).update();
            final Map<String, Object> before = row(first);
            final List<ILoggingEvent> lines;

            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                assertThatCode(poller::poll).as("a store fault kept to its row").doesNotThrowAnyException();
                lines = capture.quietEvents();
            }

            final Map<String, Object> setAside = new HashMap<>(before);
            setAside.put("row_version", (Integer) before.get("row_version") + 1);
            assertThat(row(first)).as("set aside: not claimed, its status, step, attempt and slot kept (FR-011)")
                    .isEqualTo(setAside);
            assertThat(isSetAside(first)).as("not due again for a claim period").isTrue();
            assertThat(slotHolder(slot)).as("its slot still held by it (FR-011)").isEqualTo(first);
            assertThat(row(soundRow)).as("the other batch's row in the same claim still claimed")
                    .containsEntry(STATUS, "IN_PROGRESS").containsEntry("attempt", 1)
                    .doesNotContainEntry("inflight_slot", null);
            final List<String> urls = WIREMOCK.getAllServeEvents().stream()
                    .map(event -> event.getRequest().getUrl()).toList();
            assertThat(urls).as("the other batch's row read").anyMatch(url -> url.contains(soundRow.toString()));
            assertThat(urls).as("nothing sent for the row whose template is not an array")
                    .noneMatch(url -> url.contains(first.toString()));
            assertThat(lines.stream().filter(line -> line.getLevel() == Level.ERROR)
                    .map(ILoggingEvent::getFormattedMessage))
                    .as("named once, by batch and column")
                    .singleElement().asString()
                    .contains("batch=" + broken).contains("column=bulk_resulting.template");
        }

        @Test
        void a_pending_row_of_a_batch_judged_intact_whose_template_is_no_longer_an_array_should_take_no_slot() {
            batch(broken, SOUND_TEMPLATE, "off", "now() - interval '2 hours'");
            insert(broken, first, PENDING, "now() - interval '1 minute'", "");
            poller.poll();
            assertThat(row(first)).as("the batch judged intact and its first row claimed")
                    .containsEntry(STATUS, "IN_PROGRESS").containsEntry("attempt", 1);
            jdbc.sql("UPDATE bulk_resulting SET template = CAST('{\"first\": []}' AS jsonb) WHERE bulk_id = :b")
                    .param("b", broken).update();
            insert(broken, second, PENDING, "now() - interval '1 minute'", "");
            WIREMOCK.resetRequests();
            final List<String> slotsBefore = slots();
            final List<ILoggingEvent> lines;

            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                assertThatCode(poller::poll).as("a store fault kept to its row").doesNotThrowAnyException();
                lines = capture.quietEvents();
            }

            assertThat(row(second)).as("not claimed, no slot taken").containsEntry(STATUS, PENDING)
                    .containsEntry("attempt", 0).containsEntry("inflight_slot", null).containsEntry("unclaimed", true)
                    .containsEntry(FAILURE_CODE, null);
            assertThat(isSetAside(second)).as("not due again for a claim period").isTrue();
            assertThat(slots()).as("no slot taken or freed").isEqualTo(slotsBefore);
            assertThat(WIREMOCK.getAllServeEvents()).as("nothing sent for it")
                    .noneMatch(event -> event.getRequest().getUrl().contains(second.toString()));
            assertThat(lines.stream().filter(line -> line.getLevel() == Level.ERROR)
                    .map(ILoggingEvent::getFormattedMessage))
                    .as("named once, by batch, hearing and column")
                    .singleElement().asString().startsWith("Row left unclaimed")
                    .contains("batch=" + broken).contains("hearing=" + second)
                    .contains("column=bulk_resulting.template");
        }

        @Test
        void slot_holders_as_many_as_workers_whose_template_is_no_longer_an_array_should_be_met_once_per_claim_period() {
            batch(broken, SOUND_TEMPLATE, "off", "now() - interval '2 hours'");
            final List<Integer> tokens = jdbc.sql("SELECT token_id FROM bulk_inflight ORDER BY token_id LIMIT :n")
                    .param("n", workers).query(Integer.class).list();
            final List<UUID> holders = new ArrayList<>();
            for (final Integer token : tokens) {
                final UUID holder = UUID.randomUUID();
                insert(broken, holder, "IN_PROGRESS", "now() - interval '1 minute'",
                        "attempt = 1, step_started_at = now()");
                jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :t")
                        .param("b", broken).param("h", holder).param("t", token).update();
                jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :t WHERE hearing_id = :h")
                        .param("t", token).param("h", holder).update();
                holders.add(holder);
            }
            jdbc.sql("UPDATE bulk_resulting SET template = CAST('7' AS jsonb) WHERE bulk_id = :b")
                    .param("b", broken).update();

            final List<ILoggingEvent> lines;

            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                assertThatCode(poller::poll).doesNotThrowAnyException();
                assertThatCode(poller::poll).doesNotThrowAnyException();
                lines = capture.quietEvents();
            }

            assertThat(lines.stream().filter(line -> line.getLevel() == Level.ERROR)
                    .map(ILoggingEvent::getFormattedMessage).filter(line -> line.startsWith("Row left unclaimed")))
                    .as("each met by the first poll only, so the next poll's claim places are not taken again")
                    .hasSize(holders.size());
            for (int i = 0; i < holders.size(); i++) {
                assertThat(row(holders.get(i))).as("set aside, its slot kept (FR-011)")
                        .containsEntry(STATUS, "IN_PROGRESS").containsEntry("inflight_slot", tokens.get(i))
                        .containsEntry("unclaimed", true);
                assertThat(slotHolder(tokens.get(i))).as("its slot still held by it").isEqualTo(holders.get(i));
            }
            assertThat(row(soundRow)).as("every slot still held, so the cap keeps the sound row waiting")
                    .containsEntry(STATUS, PENDING).containsEntry("inflight_slot", null);
        }

        @ParameterizedTest(name = "{0}, attempt {1}")
        @CsvSource({"DRAFT_SENT, 1", "SHARE_SENT, 1", "DRAFT_SAVED, 2"})
        void a_row_at_a_step_under_an_expired_claim_whose_template_is_no_longer_an_array_should_keep_its_slot(
                final String step, final int attempt) {
            batch(broken, SOUND_TEMPLATE, "off", "now() - interval '2 hours'");
            insert(broken, first, "IN_PROGRESS", "now() - interval '1 minute'", "attempt = " + attempt
                    + ", step = '" + step + "', step_started_at = now(), command_correlation_id = "
                    + ("DRAFT_SAVED".equals(step) ? "NULL" : "'corr-" + step + "'")
                    + ", claim_owner = 'another-instance', claim_token = gen_random_uuid(), "
                    + "claim_expires_at = now() - interval '1 minute', "
                    + "claim_deadline_at = now() - interval '2 minutes'");
            final Integer slot = jdbc.sql("SELECT min(token_id) FROM bulk_inflight").query(Integer.class).single();
            jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :t")
                    .param("b", broken).param("h", first).param("t", slot).update();
            jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :t WHERE hearing_id = :h")
                    .param("t", slot).param("h", first).update();
            jdbc.sql("UPDATE bulk_resulting SET template = CAST('7' AS jsonb) WHERE bulk_id = :b")
                    .param("b", broken).update();
            final Map<String, Object> before = row(first);
            final Map<String, Object> claimBefore = claimAndCommand(first);

            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                assertThatCode(poller::poll).as("a store fault kept to its row").doesNotThrowAnyException();
                capture.quietEvents();
            }

            final Map<String, Object> setAside = new HashMap<>(before);
            setAside.put("row_version", (Integer) before.get("row_version") + 1);
            assertThat(row(first)).as("set aside: its status, step, attempt and slot kept (FR-011)")
                    .isEqualTo(setAside).containsEntry("step", step).containsEntry("attempt", attempt);
            assertThat(claimAndCommand(first)).as("its expired claim and its command's correlation id kept")
                    .isEqualTo(claimBefore);
            assertThat(isSetAside(first)).as("not due again for a claim period").isTrue();
            assertThat(slotHolder(slot)).as("its slot still held by it while its outcome may be awaited")
                    .isEqualTo(first);
            assertThat(WIREMOCK.getAllServeEvents()).as("nothing sent or re-sent for it")
                    .noneMatch(event -> event.getRequest().getUrl().contains(first.toString()));
        }

        @Test
        void a_set_aside_row_should_be_claimed_again_once_its_template_is_restored_and_it_is_due() {
            batch(broken, SOUND_TEMPLATE, "off", "now() - interval '2 hours'");
            insert(broken, first, "IN_PROGRESS", "now() - interval '1 minute'", "attempt = 1, step_started_at = now()");
            final Integer slot = jdbc.sql("SELECT min(token_id) FROM bulk_inflight").query(Integer.class).single();
            jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :t")
                    .param("b", broken).param("h", first).param("t", slot).update();
            jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :t WHERE hearing_id = :h")
                    .param("t", slot).param("h", first).update();
            jdbc.sql("UPDATE bulk_resulting SET template = CAST('7' AS jsonb) WHERE bulk_id = :b")
                    .param("b", broken).update();
            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                poller.poll();
                capture.quietEvents();
            }
            assertThat(isSetAside(first)).as("set aside by the first poll").isTrue();
            jdbc.sql("UPDATE bulk_resulting SET template = CAST(:t AS jsonb) WHERE bulk_id = :b")
                    .param("t", SOUND_TEMPLATE).param("b", broken).update();
            jdbc.sql("UPDATE bulk_resulting_hearing SET next_attempt_at = now() - interval '1 second' "
                    + "WHERE hearing_id = :h").param("h", first).update();
            WIREMOCK.resetRequests();
            final List<ILoggingEvent> lines;

            try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
                poller.poll();
                lines = capture.quietEvents();
            }

            assertThat(WIREMOCK.getAllServeEvents()).as("claimed again and read, with its slot")
                    .anyMatch(event -> event.getRequest().getUrl().contains(first.toString()));
            assertThat(row(first)).as("carried on from the step and attempt it kept, its slot still held")
                    .containsEntry(STATUS, "IN_PROGRESS").containsEntry("step", null).containsEntry("attempt", 1)
                    .containsEntry("inflight_slot", slot);
            assertThat(lines).as("no ERROR line once its template is restored")
                    .noneMatch(line -> line.getLevel() == Level.ERROR);
        }

        private Map<String, Object> claimAndCommand(final UUID hearing) {
            return jdbc.sql("""
                            SELECT claim_owner, claim_token, claim_expires_at, claim_deadline_at, command_correlation_id
                            FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                    .param("h", hearing).query().singleRow();
        }

        private UUID slotHolder(final Integer slot) {
            return jdbc.sql("SELECT hearing_id FROM bulk_inflight WHERE token_id = :t").param("t", slot)
                    .query(UUID.class).single();
        }

        private Boolean isSetAside(final UUID hearing) {
            return jdbc.sql("SELECT next_attempt_at > now() + interval '1 minute' FROM bulk_resulting_hearing "
                    + "WHERE hearing_id = :h").param("h", hearing).query(Boolean.class).single();
        }
    }

    @Nested
    @DisplayName("The template pass's list (HearingRows.duePendingBatches)")
    class DueBatchList {

        @Test
        void the_list_should_be_oldest_due_then_earlier_batch_up_to_the_limit_leaving_out_the_skipped_batches() {
            jdbc.sql("DELETE FROM bulk_resulting_hearing WHERE hearing_id = :h").param("h", soundRow).update();
            final UUID older = UUID.randomUUID();
            final UUID newer = UUID.randomUUID();
            final UUID later = UUID.randomUUID();
            final UUID skipped = UUID.randomUUID();
            final UUID claimed = UUID.randomUUID();
            final UUID notYetDue = UUID.randomUUID();
            final UUID ref = UUID.randomUUID();
            batch(older, "[]", "enforce", "now() - interval '3 hours'");
            batch(newer, "[]", "enforce", "now() - interval '2 hours'");
            batch(later, "[]", "enforce", "now() - interval '4 hours'");
            batch(skipped, "[]", "enforce", "now() - interval '5 hours'");
            batch(claimed, "[]", "enforce", "now() - interval '5 hours'");
            batch(notYetDue, "[]", "enforce", "now() - interval '5 hours'");
            jdbc.sql("UPDATE bulk_resulting SET batch_ref = :r WHERE bulk_id = :b").param("r", ref).param("b", newer)
                    .update();
            insert(older, UUID.randomUUID(), PENDING, "now() - interval '5 minutes'", "");
            insert(newer, UUID.randomUUID(), PENDING, "now() - interval '5 minutes'", "");
            insert(newer, UUID.randomUUID(), PENDING, "now() - interval '1 minute'", "");
            insert(later, UUID.randomUUID(), PENDING, "now() - interval '3 minutes'", "");
            insert(skipped, UUID.randomUUID(), PENDING, "now() - interval '10 minutes'", "");
            insert(claimed, UUID.randomUUID(), PENDING, "now() - interval '10 minutes'",
                    "claim_owner = 'another-instance', claim_token = gen_random_uuid(), "
                            + "claim_expires_at = now() + interval '1 minute', "
                            + "claim_deadline_at = now() + interval '30 seconds'");
            insert(notYetDue, UUID.randomUUID(), PENDING, "now() + interval '1 hour'", "");

            assertThat(hearingRows.duePendingBatches(10, Set.of(skipped))).containsExactly(
                    new DueBatch(older, older), new DueBatch(newer, ref), new DueBatch(later, later));
            assertThat(hearingRows.duePendingBatches(2, Set.of(skipped))).containsExactly(
                    new DueBatch(older, older), new DueBatch(newer, ref));
        }
    }
}

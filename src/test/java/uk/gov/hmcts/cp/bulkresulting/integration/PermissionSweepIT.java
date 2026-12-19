package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.USER;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 004 User Story 3 scenarios 4 and 5 and SC-008's first half: the access re-check finding the
 * submitter's permission gone sweeps the batch (FR-018b; plan.md, Permission withdrawn), through the
 * poller, the row store and usersgroups (WireMock), with dispatch {@code unguarded}; and the races
 * plan.md lists, against the store. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.pipeline.dispatch=unguarded", "bulkresulting.pipeline.poll-interval=1h"})
class PermissionSweepIT {

    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String NO_BULK_PERMISSION = """
            {"groups": [{"groupName": "Court Clerks"}], "permissions": [{"object": "Results", "action": "View"}]}""";
    private static final String WITHDRAWN_DETAIL = "step=read;dependency=usersgroups;failure=permission-withdrawn";
    private static final UUID OTHER_BATCH = UUID.fromString("b0000000-0000-4000-8000-000000000002");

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
    private HearingRows rows;

    private final UUID initiating = UUID.randomUUID();
    private final UUID pendingNotDue = UUID.randomUUID();
    private final UUID backingOff = UUID.randomUUID();
    private final UUID read = UUID.randomUUID();
    private final UUID passedBackingOff = UUID.randomUUID();
    private final UUID done = UUID.randomUUID();
    private final UUID otherBatchs = UUID.randomUUID();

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

    /**
     * One batch with a row due (the initiating row), a PENDING row not yet due, a row backing off
     * before its re-check (slot 2), a row at READ (slot 3), a row backing off after its re-check passed
     * (slot 4) and a SUCCESS row; and another batch's PENDING row.
     */
    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
        WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(okJson(NO_BULK_PERMISSION)));
        PipelineRows.clear(jdbc);
        PipelineRows.batch(jdbc, "NOT_PRESENT");
        jdbc.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, status, hearing_count,
                                                    template_validation_mode)
                        VALUES (:b, :u, 'hash', '11111111-1111-4111-8111-111111111111', DATE '2026-12-01',
                                DATE '2026-12-01', '[]'::jsonb, 'NOT_PRESENT', 'IN_PROGRESS', 1, 'enforce')""")
                .param("b", OTHER_BATCH).param("u", USER).update();
        insert(BULK, initiating, "PENDING", null, "now() - interval '1 second'", "");
        insert(BULK, pendingNotDue, "PENDING", null, "now() + interval '1 hour'", "");
        insert(BULK, backingOff, "IN_PROGRESS", null, "now() + interval '1 hour'",
                "attempt = 1, attempts = 1, step_started_at = now()");
        holdSlot(backingOff, 2);
        insert(BULK, read, "IN_PROGRESS", "READ", "now() + interval '1 hour'",
                "attempt = 1, recheck_passed_at = now(), version_read = 0, read_targets = '[]'::jsonb");
        holdSlot(read, 3);
        insert(BULK, passedBackingOff, "IN_PROGRESS", null, "now() + interval '1 hour'",
                "attempt = 1, attempts = 1, step_started_at = now(), recheck_passed_at = now()");
        holdSlot(passedBackingOff, 4);
        insert(BULK, done, "SUCCESS", null, "NULL", "attempt = 1");
        insert(OTHER_BATCH, otherBatchs, "PENDING", null, "now() + interval '1 hour'", "");
    }

    private void insert(final UUID bulkId, final UUID hearingId, final String status, final String step,
                        final String due, final String extra) {
        jdbc.sql("INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, next_attempt_at) "
                        + "VALUES (:b, :h, :s, :step, " + due + ")")
                .param("b", bulkId).param("h", hearingId).param("s", status).param("step", step).update();
        if (!extra.isEmpty()) {
            jdbc.sql("UPDATE bulk_resulting_hearing SET " + extra + " WHERE hearing_id = :h").param("h", hearingId)
                    .update();
        }
    }

    private void holdSlot(final UUID hearingId, final int slot) {
        jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :t")
                .param("b", BULK).param("h", hearingId).param("t", slot).update();
        jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :t WHERE hearing_id = :h")
                .param("t", slot).param("h", hearingId).update();
    }

    private Map<String, Object> row(final UUID hearing) {
        return jdbc.sql("""
                        SELECT status, step, failure_code, failure_detail, inflight_slot, row_version,
                               claim_token IS NULL AS unclaimed, next_attempt_at IS NULL AS not_due
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    /** Every row but the initiating one, as JSON text, so arrays compare by value. */
    private List<String> everyOtherRow() {
        return jdbc.sql("SELECT row_to_json(h)::text FROM bulk_resulting_hearing h WHERE hearing_id <> :h "
                        + "ORDER BY hearing_id").param("h", initiating).query(String.class).list();
    }

    private List<String> slots() {
        return jdbc.sql("SELECT row_to_json(s)::text FROM bulk_inflight s ORDER BY token_id").query(String.class).list();
    }

    private String batch(final UUID bulkId) {
        return jdbc.sql("""
                        SELECT status || ':' || hearing_count || ':' || done_count || ':' || failed_count || ':'
                               || not_taken_count FROM bulk_resulting WHERE bulk_id = :b""")
                .param("b", bulkId).query(String.class).single();
    }

    private List<UUID> slotHolders() {
        return jdbc.sql("SELECT hearing_id FROM bulk_inflight WHERE hearing_id IS NOT NULL ORDER BY token_id")
                .query(UUID.class).list();
    }

    private void withdrawn(final UUID hearing) {
        assertThat(row(hearing)).as("withdrawn").containsEntry("status", "NOT_ELIGIBLE")
                .containsEntry("failure_code", "PERMISSION_WITHDRAWN").containsEntry("failure_detail", WITHDRAWN_DETAIL)
                .containsEntry("inflight_slot", null).containsEntry("unclaimed", true).containsEntry("not_due", true);
    }

    /** The rows past their re-check, and the other batch's, as they were. */
    private void carriedOn() {
        assertThat(row(read)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "READ")
                .containsEntry("inflight_slot", 3).containsEntry("failure_code", null);
        assertThat(row(passedBackingOff)).containsEntry("status", "IN_PROGRESS").containsEntry("inflight_slot", 4)
                .containsEntry("failure_code", null);
        assertThat(row(done)).containsEntry("status", "SUCCESS");
        assertThat(row(otherBatchs)).containsEntry("status", "PENDING").containsEntry("failure_code", null);
    }

    private PipelineRow claimFirst(final String owner) {
        final List<PipelineRow> claimed = rows.claim(owner, 1, Set.of(BULK));
        assertThat(claimed).hasSize(1);
        return claimed.getFirst();
    }

    private void makeDue(final UUID hearing) {
        jdbc.sql("UPDATE bulk_resulting_hearing SET next_attempt_at = now() - interval '1 minute' WHERE hearing_id = :h")
                .param("h", hearing).update();
    }

    @Nested
    @DisplayName("The permission gone (US3 scenario 4; SC-008, first half; FR-018b)")
    class Withdrawn {

        @Test
        void every_row_not_yet_past_its_recheck_should_be_withdrawn_together_and_the_rest_carry_on() {
            poller.poll();

            withdrawn(initiating);
            withdrawn(pendingNotDue);
            withdrawn(backingOff);
            carriedOn();
            assertThat(slotHolders()).as("slots freed, those past the re-check kept")
                    .containsExactly(read, passedBackingOff);
            assertThat(batch(BULK)).as("rolled up, still open").isEqualTo("IN_PROGRESS:6:1:3:0");
            assertThat(batch(OTHER_BATCH)).isEqualTo("IN_PROGRESS:1:0:0:0");
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(PERMISSIONS)));
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/hearing-query-api/.*")));
            assertThat(WIREMOCK.findAll(postRequestedFor(anyUrl()))).as("nothing written to hearing").isEmpty();
        }

        @Test
        void the_last_open_rows_withdrawn_should_settle_the_batch() {
            jdbc.sql("UPDATE bulk_resulting_hearing SET recheck_passed_at = NULL WHERE hearing_id IN (:r, :p)")
                    .param("r", read).param("p", passedBackingOff).update();
            jdbc.sql("UPDATE bulk_resulting_hearing SET step = NULL WHERE hearing_id = :r").param("r", read).update();

            poller.poll();

            List.of(initiating, pendingNotDue, backingOff, read, passedBackingOff).forEach(PermissionSweepIT.this::withdrawn);
            assertThat(slotHolders()).isEmpty();
            assertThat(batch(BULK)).isEqualTo("PARTIAL:6:1:5:0");
        }
    }

    @Test
    void usersgroups_unavailable_should_back_off_the_row_alone_neither_refused_nor_passed() {
        WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(aResponse().withStatus(503)));

        poller.poll();

        assertThat(row(initiating)).containsEntry("status", "IN_PROGRESS").containsEntry("failure_code", null)
                .containsEntry("failure_detail", "step=read;dependency=usersgroups;status=503");
        assertThat(row(pendingNotDue)).containsEntry("status", "PENDING");
        assertThat(row(backingOff)).containsEntry("status", "IN_PROGRESS").containsEntry("inflight_slot", 2);
        carriedOn();
    }

    @Nested
    @DisplayName("Races (plan.md, Testing: PermissionSweepIT)")
    class Races {

        @Test
        void a_row_claimed_by_another_worker_should_be_swept_and_that_workers_later_write_lost() {
            makeDue(backingOff);
            final PipelineRow theirs = claimFirst("other-instance");
            assertThat(theirs.ref().hearingId()).as("the slot holder is claimed first").isEqualTo(backingOff);

            poller.poll();

            withdrawn(backingOff);
            withdrawn(initiating);
            assertThat(rows.backOff(theirs, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=read;dependency=hearing;status=503", true)).as("their write loses").isFalse();
            assertThat(rows.recordRead(theirs, 0, new ReadTargets(List.of()))).isFalse();
            withdrawn(backingOff);
            assertThat(slotHolders()).containsExactly(read, passedBackingOff);
        }

        @Test
        void a_first_claim_of_a_pending_row_racing_the_sweep_should_lose_its_write() {
            makeDue(pendingNotDue);
            jdbc.sql("UPDATE bulk_resulting_hearing SET next_attempt_at = now() WHERE hearing_id = :h")
                    .param("h", initiating).update();
            final PipelineRow theirs = claimFirst("other-instance");
            assertThat(theirs.ref().hearingId()).isEqualTo(pendingNotDue);

            poller.poll();

            withdrawn(pendingNotDue);
            assertThat(rows.recordRead(theirs, 0, new ReadTargets(List.of()))).isFalse();
            withdrawn(pendingNotDue);
        }

        @Test
        void a_recheck_pass_recorded_before_the_sweep_should_carry_on() {
            makeDue(backingOff);
            final PipelineRow theirs = claimFirst("other-instance");
            assertThat(rows.recordRead(theirs, 0, new ReadTargets(List.of()))).isTrue();
            // A row at READ is claimed for its save (Phase 7); kept from this poll, which is the sweep's.
            jdbc.sql("UPDATE bulk_resulting_hearing SET next_attempt_at = now() + interval '1 hour' WHERE hearing_id = :h")
                    .param("h", backingOff).update();

            poller.poll();

            assertThat(row(backingOff)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "READ")
                    .containsEntry("inflight_slot", 2);
            withdrawn(initiating);
            withdrawn(pendingNotDue);
        }

        @Test
        void a_recheck_pass_recorded_while_the_sweep_waits_for_a_slot_should_carry_on() throws Exception {
            makeDue(backingOff);
            final PipelineRow theirs = claimFirst("other-instance");
            assertThat(theirs.ref().hearingId()).isEqualTo(backingOff);

            sweepAfterItSelects(backingOff, held -> assertThat(rows.recordRead(theirs, 0, new ReadTargets(List.of())))
                    .as("their pass lands after the sweep chose its candidates").isTrue());

            assertThat(row(backingOff)).as("re-filtered under the lock: left")
                    .containsEntry("status", "IN_PROGRESS").containsEntry("step", "READ")
                    .containsEntry("inflight_slot", 2).containsEntry("failure_code", null);
            assertThat(slotHolders()).containsExactly(backingOff, read, passedBackingOff);
        }

        @Test
        void a_row_parked_while_the_sweep_waits_for_a_slot_should_be_left() throws Exception {
            sweepAfterItSelects(backingOff, held -> {
                try (PreparedStatement park = held.prepareStatement("""
                        UPDATE bulk_resulting_hearing SET status = 'UNCONFIRMED', inflight_slot = NULL,
                               row_version = row_version + 1 WHERE hearing_id = ?""")) {
                    park.setObject(1, backingOff);
                    park.executeUpdate();
                }
            });

            assertThat(row(backingOff)).as("re-filtered under the lock: left")
                    .containsEntry("status", "UNCONFIRMED").containsEntry("failure_code", null);
            assertThat(slotHolders()).containsExactly(backingOff, read, passedBackingOff);
        }

        /**
         * Claims the initiating row and runs its sweep while another connection holds {@code holder}'s
         * slot, so that the sweep waits after choosing its candidates; runs {@code meanwhile}, commits and
         * lets the sweep finish. The initiating row and the PENDING row not due are withdrawn either way.
         */
        private void sweepAfterItSelects(final UUID holder, final Meanwhile meanwhile) throws Exception {
            final PipelineRow mine = claimFirst("this-instance");
            assertThat(mine.ref().hearingId()).isEqualTo(initiating);
            final CompletableFuture<Integer> swept;
            try (Connection held = dataSource.getConnection()) {
                held.setAutoCommit(false);
                try (PreparedStatement lock = held.prepareStatement(
                        "SELECT token_id FROM bulk_inflight WHERE hearing_id = ? FOR UPDATE")) {
                    lock.setObject(1, holder);
                    lock.executeQuery().close();
                }
                swept = CompletableFuture.supplyAsync(() -> rows.withdrawPermission(mine, WITHDRAWN_DETAIL));
                TimeUnit.MILLISECONDS.sleep(500);
                assertThat(swept).as("the sweep waits for the slot").isNotDone();
                meanwhile.run(held);
                held.commit();
            }

            assertThat(swept.get(10, TimeUnit.SECONDS)).as("the initiating row and the PENDING row only").isEqualTo(2);
            withdrawn(initiating);
            withdrawn(pendingNotDue);
            carriedOn();
            assertThat(batch(BULK)).as("rolled up, still open").isEqualTo("IN_PROGRESS:6:1:2:0");
        }

        @Test
        void a_claim_while_the_sweep_holds_the_batch_should_skip_its_rows() throws SQLException {
            makeDue(backingOff);
            try (Connection sweep = dataSource.getConnection()) {
                sweep.setAutoCommit(false);
                lockBatch(sweep);

                assertThat(rows.claim("other-instance", 10, Set.of(BULK, OTHER_BATCH))).as("the batch is locked: no claim, no slot").isEmpty();
                sweep.rollback();
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {
            "claim_token = gen_random_uuid(), claim_owner = 'another-instance', row_version = row_version + 1",
            "claim_deadline_at = clock_timestamp() - interval '1 second'",
            "status = 'PENDING'",
            "step = 'DRAFT_SAVED'"
        })
        void the_initiating_claim_replaced_or_expired_while_waiting_for_a_lock_should_roll_the_whole_sweep_back(
                final String change) throws Exception {
            final PipelineRow mine = claimFirst("this-instance");
            assertThat(mine.ref().hearingId()).isEqualTo(initiating);
            final List<String> rowsBefore = everyOtherRow();
            final List<String> slotsBefore = slots();
            final CompletableFuture<Integer> swept;
            try (Connection other = dataSource.getConnection()) {
                other.setAutoCommit(false);
                lockBatch(other);
                swept = CompletableFuture.supplyAsync(() -> rows.withdrawPermission(mine, WITHDRAWN_DETAIL));
                TimeUnit.MILLISECONDS.sleep(500);
                assertThat(swept).as("the sweep waits for the batch").isNotDone();
                try (PreparedStatement update = other.prepareStatement(
                        "UPDATE bulk_resulting_hearing SET " + change + " WHERE hearing_id = ?")) {
                    update.setObject(1, initiating);
                    update.executeUpdate();
                }
                other.commit();
            }

            assertThat(swept.get(10, TimeUnit.SECONDS)).as("lost: nothing written").isZero();
            assertThat(row(initiating)).doesNotContainEntry("status", "NOT_ELIGIBLE").containsEntry("failure_code", null)
                    .containsEntry("inflight_slot", mine.inflightSlot());
            assertThat(everyOtherRow()).as("no other row changed").isEqualTo(rowsBefore);
            assertThat(slots()).as("no slot changed").isEqualTo(slotsBefore);
        }

        private void lockBatch(final Connection connection) throws SQLException {
            try (PreparedStatement lock = connection.prepareStatement(
                    "SELECT bulk_id FROM bulk_resulting WHERE bulk_id = ? FOR UPDATE")) {
                lock.setObject(1, BULK);
                lock.executeQuery().close();
            }
        }
    }

    /** What happens while the sweep waits, on the connection holding the slot. */
    @FunctionalInterface
    private interface Meanwhile {
        void run(Connection held) throws SQLException;
    }
}

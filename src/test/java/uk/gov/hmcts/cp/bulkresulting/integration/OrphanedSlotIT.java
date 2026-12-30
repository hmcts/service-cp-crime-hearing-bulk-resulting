package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileDecider;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileRunner;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileSettings;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunCounts;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunCutOffException;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunOutcome;
import uk.gov.hmcts.cp.bulkresulting.reconcile.TakenSlot;
import uk.gov.hmcts.cp.bulkresulting.scheduling.JdbcRunLock;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineInvariants;

/**
 * 006 User Story 5: the in-flight cap never shrinks (FR-023; SC-004; data-model.md, Orphaned slots). A taken
 * slot that no PENDING or IN_PROGRESS row records is freed by the next run, judged from the rows, never from
 * how long it has been held; a slot an active row records, or one taken again since the run read it, is
 * kept. Each run is the real runner, called directly with a lease from {@link JdbcRunLock}, over the real
 * store, fence, decider and reader; no Spring context, one schema migrated by Flyway from V1. A final row
 * cannot record a slot (V3's slot check), so an orphan is seeded as 004 would leave one after a fault: the
 * slot's holder columns set, the row final with no {@code inflight_slot}. Every fixture is synthetic.
 */
@Testcontainers
@DisplayName("Orphaned slots freed, judged from the rows (US5; FR-023)")
class OrphanedSlotIT {

    private static final String SCHEMA = "orphaned_slot";
    private static final ReconcileSettings SETTINGS = new ReconcileSettings(Duration.ofMinutes(5),
            Duration.ofMinutes(30), Duration.ofSeconds(255), Duration.ofSeconds(30), Duration.ofSeconds(30),
            Duration.ofSeconds(2), Duration.ofSeconds(10), 10, 10, 50, Duration.ofHours(24), Duration.ofSeconds(60));
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777d01");
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111d01");
    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000d01");
    private static final UUID BULK_OTHER = UUID.fromString("b0000000-0000-4000-8000-000000000d02");
    private static final Duration PATIENCE = Duration.ofSeconds(30);
    private static final int CAP = 10;
    private static final int LOWERED_CAP = 5;
    private static final AtomicReference<RunCounts> FINISHED = new AtomicReference<>();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());

    private static DataSource dataSource;
    private static JdbcClient client;
    private static DataSourceTransactionManager transactionManager;
    private static JdbcRunLock lock;
    private static JdbcReconcileStore store;
    private static ReconcileRunner runner;

    @BeforeAll
    static void start() {
        WIREMOCK.start();
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(SCHEMA).locations("classpath:db/migration").load().migrate();
        final String url = POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + SCHEMA;
        dataSource = new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
        client = JdbcClient.create(dataSource);
        transactionManager = new DataSourceTransactionManager(dataSource);
        store = storeWithCap(CAP);
        lock = new JdbcRunLock(client, SETTINGS.lockAtMostFor(), SETTINGS.lockAtLeastFor(), SETTINGS.runMargin(),
                "orphan-it", System::nanoTime);
        runner = runnerOver(store);
    }

    @AfterAll
    static void stop() {
        WIREMOCK.stop();
    }

    @BeforeEach
    void empty() {
        WIREMOCK.resetAll();
        FINISHED.set(null);
        client.sql("DELETE FROM bulk_job_lock").update();
        client.sql("UPDATE bulk_resulting_hearing SET inflight_slot = NULL").update();
        client.sql("UPDATE bulk_inflight SET hearing_id = NULL, bulk_id = NULL, taken_at = NULL").update();
        for (final String table : List.of("bulk_draft_owner", "bulk_resulting_hearing", "bulk_resulting")) {
            client.sql("DELETE FROM " + table).update();
        }
        batch(BULK);
    }

    private static void batch(final UUID bulkId) {
        client.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode)
                        VALUES (:b, :u, 'hash', :c, DATE '2026-12-01', DATE '2026-12-01', CAST('[{}]' AS jsonb),
                                'NOT_PRESENT', CAST('{"firstName": "Synthetic"}' AS jsonb), 'IN_PROGRESS', 1,
                                'enforce')""")
                .param("b", bulkId).param("u", SUBMITTER).param("c", COURT).update();
    }

    @AfterEach
    void invariantsAndNoCommand() {
        PipelineInvariants.check(client, CAP);
        assertThat(WIREMOCK.findAll(postRequestedFor(anyUrl()))).as("reconcile sends no command").isEmpty();
    }

    // ---------------------------------------------------------------- rig

    private static JdbcReconcileStore storeWithCap(final int cap) {
        return new JdbcReconcileStore(client, new TransactionTemplate(transactionManager), SETTINGS.giveUpBudget(),
                SETTINGS.eventWait(), SETTINGS.verificationPeriod(), Duration.ofSeconds(5), Duration.ofSeconds(5),
                new RunFence(client, ReconcileConfiguration.fenceTransactions(transactionManager), System::nanoTime),
                new NoOpPipelineObserver(), cap);
    }

    private static ReconcileRunner runnerOver(final JdbcReconcileStore over) {
        final ReconcileObserver observer = new ReconcileObserver() {
            @Override
            public void runFinished(final UUID runId, final RunOutcome outcome, final Instant start, final Instant end,
                                    final RunCounts counts) {
                FINISHED.set(counts);
            }
        };
        return new ReconcileRunner(over, new ReconcileHearingReader(Loopback.baseUrl(WIREMOCK),
                SETTINGS.connectTimeout(), SETTINGS.readTimeout(), new NoOpCallObserver()), new ReconcileDecider(),
                observer, SETTINGS, System::nanoTime);
    }

    /** One run of the runner given under a fresh lease, completed; its counts. */
    private static RunCounts run(final ReconcileRunner over) {
        final RunLease lease = lock.acquire().orElseThrow();
        try {
            assertThat(over.run(lease)).as("the run completes").isEqualTo(RunOutcome.COMPLETED);
        } finally {
            lock.release(lease);
            client.sql("DELETE FROM bulk_job_lock").update();
        }
        return FINISHED.get();
    }

    // ---------------------------------------------------------------- seeding

    /** A row of the batch with the status given, at SHARE_SENT, not claimed and not due. */
    private static UUID row(final String status) {
        final UUID hearing = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            updated_at, row_version)
                        VALUES (:b, :h, :s, 'SHARE_SENT', 1, 3, now() - interval '10 minutes', 5)""")
                .param("b", BULK).param("h", hearing).param("s", status).update();
        return hearing;
    }

    /** The slot given held by the hearing since the time given ago, set by SQL as a fault would leave it. */
    private static void hold(final int slot, final UUID hearing, final String age) {
        client.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() - CAST(:age AS interval)"
                        + " WHERE token_id = :slot")
                .param("b", BULK).param("h", hearing).param("age", age).param("slot", slot).update();
    }

    /** An active row (PENDING or IN_PROGRESS) holding the slot given on both sides, as 004's claim sets it. */
    private static UUID activeHolder(final String status, final int slot, final String age) {
        final UUID hearing = row(status);
        hold(slot, hearing, age);
        client.sql("UPDATE bulk_resulting_hearing SET inflight_slot = CAST(:slot AS smallint) WHERE hearing_id = :h")
                .param("slot", slot).param("h", hearing).update();
        return hearing;
    }

    /** The slot's holder columns: hearing, batch and whether it has a taken time. */
    private static Map<String, Object> slot(final int slot) {
        return client.sql("""
                        SELECT hearing_id, bulk_id, taken_at IS NOT NULL AS taken
                        FROM bulk_inflight WHERE token_id = :slot""")
                .param("slot", slot).query().singleRow();
    }

    private static boolean free(final int slot) {
        final Map<String, Object> holder = slot(slot);
        return holder.get("hearing_id") == null && holder.get("bulk_id") == null
                && Boolean.FALSE.equals(holder.get("taken"));
    }

    private static Integer recordedSlot(final UUID hearing) {
        return client.sql("SELECT inflight_slot FROM bulk_resulting_hearing WHERE hearing_id = :h")
                .param("h", hearing).query(Integer.class).optional().orElse(null);
    }

    private static TakenSlot taken(final int slot) {
        return store.takenSlots().stream().filter(taken -> taken.tokenId() == slot).findFirst().orElseThrow();
    }

    // ---------------------------------------------------------------- cases

    @Test
    @DisplayName("US5 sc 1: a slot whose holder row is final is free by the end of the next run, every holder column "
            + "cleared, and counted")
    void a_slot_whose_holder_is_final_should_be_freed_by_the_next_run() {
        final UUID done = row("SUCCESS");
        hold(3, done, "1 minute");
        final UUID failed = row("NOT_SHARED");
        hold(4, failed, "2 minutes");

        final RunCounts counts = run(runner);

        assertThat(free(3)).as("expected slot 3 free").isTrue();
        assertThat(free(4)).as("expected slot 4 free").isTrue();
        assertThat(recordedSlot(done)).as("the holder's row records no slot").isNull();
        assertThat(counts.slotsFreed()).as("both counted as freed").isEqualTo(2);
        assertThat(counts.carriedForward()).as("nothing carried forward").isZero();
    }

    @Test
    @DisplayName("US5 sc 1: a slot whose holder row is UNCONFIRMED (no slot recorded) is an orphan and freed")
    void a_slot_whose_holder_is_unconfirmed_should_be_freed() {
        final UUID waiting = row("UNCONFIRMED");
        hold(2, waiting, "30 seconds");

        final RunCounts counts = run(runner);

        assertThat(free(2)).as("expected slot 2 free").isTrue();
        assertThat(counts.slotsFreed()).isEqualTo(1);
    }

    @Test
    @DisplayName("US5 sc 2: a slot recorded by a PENDING or IN_PROGRESS row, however old, is kept")
    void a_slot_an_active_row_records_should_be_kept_however_old() {
        final UUID pending = activeHolder("PENDING", 1, "7 days");
        final UUID inProgress = activeHolder("IN_PROGRESS", 2, "30 days");

        final RunCounts counts = run(runner);

        assertThat(slot(1)).containsEntry("hearing_id", pending).containsEntry("bulk_id", BULK)
                .containsEntry("taken", true);
        assertThat(slot(2)).containsEntry("hearing_id", inProgress).containsEntry("bulk_id", BULK)
                .containsEntry("taken", true);
        assertThat(recordedSlot(pending)).isEqualTo(1);
        assertThat(recordedSlot(inProgress)).isEqualTo(2);
        assertThat(counts.slotsFreed()).as("nothing freed").isZero();
    }

    @Test
    @DisplayName("US5 sc 2: an orphan taken again by another row between the run's read and its change is kept")
    void an_orphan_taken_again_by_another_row_since_the_read_should_be_kept() {
        final UUID done = row("SUCCESS");
        hold(3, done, "1 minute");
        final TakenSlot read = taken(3);
        assertThat(read.recorded()).as("read as an orphan").isFalse();
        // Freed by another writer, then taken by an active row, both sides, before the change.
        client.sql("UPDATE bulk_inflight SET bulk_id = NULL, hearing_id = NULL, taken_at = NULL WHERE token_id = 3")
                .update();
        final UUID retaken = activeHolder("IN_PROGRESS", 3, "0 seconds");

        final boolean freed = underLease(lease -> store.freeOrphan(lease, read));

        assertThat(freed).as("the change is lost").isFalse();
        assertThat(slot(3)).as("held by the row that took it").containsEntry("hearing_id", retaken)
                .containsEntry("taken", true);
        assertThat(recordedSlot(retaken)).isEqualTo(3);
    }

    @Test
    @DisplayName("US5 sc 2: an orphan whose taken time changed since the read is kept (the read's taken time is "
            + "matched), and freed by the next run")
    void an_orphan_taken_again_with_a_later_taken_time_should_be_kept() {
        final UUID done = row("SUCCESS");
        hold(3, done, "1 hour");
        final TakenSlot read = taken(3);
        hold(3, done, "0 seconds");

        final boolean freed = underLease(lease -> store.freeOrphan(lease, read));

        assertThat(freed).as("the change is lost").isFalse();
        assertThat(slot(3)).containsEntry("hearing_id", done).containsEntry("taken", true);

        assertThat(run(runner).slotsFreed()).as("the next run reads it again and frees it").isEqualTo(1);
        assertThat(free(3)).as("expected slot 3 free").isTrue();
    }

    @Test
    @DisplayName("US5 sc 2: a slot read as an orphan but recorded by an active row by the time of the change is "
            + "kept: the store checks the rows again under the slot's lock")
    void a_slot_recorded_by_an_active_row_at_the_change_should_be_kept() {
        final UUID inProgress = activeHolder("IN_PROGRESS", 4, "5 minutes");
        final TakenSlot holder = taken(4);
        final TakenSlot staleRead = new TakenSlot(holder.tokenId(), holder.hearingId(), holder.bulkId(),
                holder.takenAt(), false);

        final boolean freed = underLease(lease -> store.freeOrphan(lease, staleRead));

        assertThat(freed).as("the change is lost").isFalse();
        assertThat(slot(4)).containsEntry("hearing_id", inProgress).containsEntry("taken", true);
        assertThat(recordedSlot(inProgress)).isEqualTo(4);
    }

    @Test
    @DisplayName("US5 sc 2: a slot read as an orphan but recorded by a PENDING row by the time of the change is kept: "
            + "PENDING counts as active in the check under the slot's lock")
    void a_slot_recorded_by_a_pending_row_at_the_change_should_be_kept() {
        final UUID pending = activeHolder("PENDING", 4, "5 minutes");
        final TakenSlot holder = taken(4);
        final TakenSlot staleRead = new TakenSlot(holder.tokenId(), holder.hearingId(), holder.bulkId(),
                holder.takenAt(), false);

        final boolean freed = underLease(lease -> store.freeOrphan(lease, staleRead));

        assertThat(freed).as("the change is lost").isFalse();
        assertThat(slot(4)).containsEntry("hearing_id", pending).containsEntry("taken", true);
        assertThat(recordedSlot(pending)).isEqualTo(4);
    }

    @Test
    @DisplayName("US5 sc 2: an orphan whose holder hearing changed since the read, its taken time the same, is kept "
            + "(the read's hearing is matched under the slot's lock), and freed by the next run")
    void an_orphan_held_by_another_hearing_with_the_same_taken_time_should_be_kept() {
        final UUID first = row("SUCCESS");
        hold(3, first, "1 minute");
        final TakenSlot read = taken(3);
        final UUID second = row("NOT_SHARED");
        client.sql("UPDATE bulk_inflight SET hearing_id = :h WHERE token_id = 3").param("h", second).update();
        assertThat(taken(3).takenAt()).as("the taken time unchanged").isEqualTo(read.takenAt());

        final boolean freed = underLease(lease -> store.freeOrphan(lease, read));

        assertThat(freed).as("the change is lost").isFalse();
        assertThat(slot(3)).containsEntry("hearing_id", second).containsEntry("bulk_id", BULK)
                .containsEntry("taken", true);

        assertThat(run(runner).slotsFreed()).as("the next run reads it again and frees it").isEqualTo(1);
        assertThat(free(3)).as("expected slot 3 free").isTrue();
    }

    @Test
    @DisplayName("US5 sc 2: an orphan whose holder batch changed since the read, its hearing and taken time the same, "
            + "is kept (the read's batch is matched under the slot's lock), and freed by the next run")
    void an_orphan_held_for_another_batch_with_the_same_taken_time_should_be_kept() {
        final UUID hearing = row("SUCCESS");
        hold(3, hearing, "1 minute");
        final TakenSlot read = taken(3);
        batch(BULK_OTHER);
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            updated_at, row_version)
                        VALUES (:b, :h, 'SUCCESS', 'SHARE_SENT', 1, 3, now() - interval '10 minutes', 5)""")
                .param("b", BULK_OTHER).param("h", hearing).update();
        client.sql("UPDATE bulk_inflight SET bulk_id = :b WHERE token_id = 3").param("b", BULK_OTHER).update();
        assertThat(taken(3).takenAt()).as("the taken time unchanged").isEqualTo(read.takenAt());

        final boolean freed = underLease(lease -> store.freeOrphan(lease, read));

        assertThat(freed).as("the change is lost").isFalse();
        assertThat(slot(3)).containsEntry("hearing_id", hearing).containsEntry("bulk_id", BULK_OTHER)
                .containsEntry("taken", true);

        assertThat(run(runner).slotsFreed()).as("the next run reads it again and frees it").isEqualTo(1);
        assertThat(free(3)).as("expected slot 3 free").isTrue();
    }

    @Test
    @DisplayName("US5 sc 2: an orphan taken again by its own hearing in a transaction still open when the free reaches "
            + "the slot is kept: the slot is locked before the rows are checked, so the free skips the slot whose lock "
            + "is held (or, with no lock, would see the new taken time only after it commits)")
    void an_orphan_taken_again_while_the_free_waits_on_the_slot_should_be_kept() throws SQLException,
            InterruptedException, ExecutionException, TimeoutException {
        final UUID hearing = row("SUCCESS");
        hold(3, hearing, "1 minute");
        final TakenSlot read = taken(3);
        final CompletableFuture<Boolean> freeing;
        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (PreparedStatement lockSlot = other.prepareStatement(
                         "SELECT token_id FROM bulk_inflight WHERE token_id = 3 FOR UPDATE");
                 PreparedStatement retake = other.prepareStatement(
                         "UPDATE bulk_inflight SET taken_at = clock_timestamp() WHERE token_id = 3");
                 PreparedStatement record = other.prepareStatement("""
                         UPDATE bulk_resulting_hearing SET status = 'IN_PROGRESS', inflight_slot = 3
                         WHERE bulk_id = ? AND hearing_id = ?""")) {
                lockSlot.executeQuery().close();
                retake.executeUpdate();
                record.setObject(1, BULK);
                record.setObject(2, hearing);
                record.executeUpdate();
                freeing = CompletableFuture.supplyAsync(() -> underLease(lease -> store.freeOrphan(lease, read)));
                awaitDoneOrALockWait(freeing);
                other.commit();
            }
        }

        assertThat(freeing.get(PATIENCE.toSeconds(), TimeUnit.SECONDS)).as("the change is lost").isFalse();
        assertThat(slot(3)).as("held by the hearing that took it again").containsEntry("hearing_id", hearing)
                .containsEntry("bulk_id", BULK).containsEntry("taken", true);
        assertThat(recordedSlot(hearing)).as("its row still records the slot").isEqualTo(3);
    }

    @Test
    @DisplayName("FR-023: a slot above a lowered cap with no active holder is freed; one above it held by an active "
            + "row is kept")
    void a_slot_above_a_lowered_cap_with_no_active_holder_should_be_freed() {
        final UUID done = row("CONFLICT");
        hold(8, done, "3 minutes");
        final UUID active = activeHolder("IN_PROGRESS", 9, "3 minutes");
        final ReconcileRunner lowered = runnerOver(storeWithCap(LOWERED_CAP));

        final RunCounts counts = run(lowered);

        assertThat(free(8)).as("expected slot 8 free").isTrue();
        assertThat(slot(9)).as("an active holder's slot is never freed, above the cap or not")
                .containsEntry("hearing_id", active);
        assertThat(counts.slotsFreed()).isEqualTo(1);
    }

    @Test
    @DisplayName("One transaction: a free whose commit starts after the run's cutoff is refused (BR001) and the slot "
            + "stays held, holder columns unchanged")
    void a_free_committing_after_the_cutoff_should_land_nothing() {
        final UUID done = row("SUCCESS");
        hold(5, done, "1 minute");
        final TakenSlot read = taken(5);
        final JdbcRunLock shortLock = new JdbcRunLock(client, Duration.ofSeconds(3), Duration.ofMillis(1),
                Duration.ofSeconds(1), "orphan-it-short", System::nanoTime);
        final RunLease lease = shortLock.acquire().orElseThrow();
        final RunFence pausing = new RunFence(client, ReconcileConfiguration.fenceTransactions(transactionManager),
                System::nanoTime) {
            @Override
            protected void pauseAt(final PausePoint point) {
                awaitDatabaseClockPast(lease.cutoff());
            }
        };
        final JdbcReconcileStore pausedStore = new JdbcReconcileStore(client,
                new TransactionTemplate(transactionManager), SETTINGS.giveUpBudget(), SETTINGS.eventWait(),
                SETTINGS.verificationPeriod(), Duration.ofSeconds(5), Duration.ofSeconds(5), pausing, new NoOpPipelineObserver(), CAP);
        try {
            assertThatThrownBy(() -> pausedStore.freeOrphan(lease, read)).as("cut off at commit")
                    .isInstanceOf(RunCutOffException.class).hasMessageContaining("COMMIT_REFUSED");
        } finally {
            shortLock.release(lease);
            client.sql("DELETE FROM bulk_job_lock").update();
        }

        assertThat(slot(5)).as("nothing landed").containsEntry("hearing_id", done).containsEntry("bulk_id", BULK)
                .containsEntry("taken", true);

        run(runner);
        assertThat(free(5)).as("expected slot 5 free on the next run").isTrue();
    }

    @Test
    @DisplayName("Bounds: a free meeting the slot's lock held in another session skips the slot at once (FOR UPDATE "
            + "SKIP LOCKED), well before the cutoff on the database clock: not cut off, nothing landed, and the slot "
            + "is freed by the next run")
    void a_free_meeting_the_slots_lock_held_should_skip_the_slot_at_once() throws SQLException {
        final UUID done = row("SUCCESS");
        hold(6, done, "1 minute");
        final TakenSlot read = taken(6);
        final JdbcRunLock shortLock = new JdbcRunLock(client, Duration.ofSeconds(4), Duration.ofMillis(1),
                Duration.ofSeconds(1), "orphan-it-bounds", System::nanoTime);
        final OffsetDateTime cutoffAt;
        final OffsetDateTime endedAt;
        final AtomicReference<Boolean> freed = new AtomicReference<>();
        final Throwable thrown;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement lockSlot = holder.prepareStatement(
                    "SELECT token_id FROM bulk_inflight WHERE token_id = ? FOR UPDATE")) {
                lockSlot.setInt(1, 6);
                lockSlot.executeQuery().close();
            }
            final RunLease lease = shortLock.acquire().orElseThrow();
            cutoffAt = OffsetDateTime.ofInstant(lease.cutoff(), ZoneOffset.UTC);
            try {
                thrown = catchThrowable(() -> freed.set(store.freeOrphan(lease, read)));
                endedAt = client.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
            } finally {
                holder.rollback();
                shortLock.release(lease);
                client.sql("DELETE FROM bulk_job_lock").update();
            }
        }

        assertThat(thrown).as("not cut off: the slot whose lock is held is skipped").isNull();
        assertThat(freed.get()).as("the slot skipped, not freed").isFalse();
        assertThat(endedAt).as("ended at once, a second or more before the cutoff on the database clock")
                .isBefore(cutoffAt.minus(Duration.ofSeconds(1)));
        assertThat(slot(6)).as("nothing landed").containsEntry("hearing_id", done).containsEntry("taken", true);

        run(runner);
        assertThat(free(6)).as("expected slot 6 free on the next run").isTrue();
    }

    @Test
    @DisplayName("FR-007: a slot whose lock is held in another session no longer cuts the run off: it is skipped and "
            + "left for the next run, the slots after it are freed and the run goes on to its checks and completes")
    void a_slot_whose_lock_is_held_should_not_cut_the_run_off() throws SQLException {
        final UUID busy = row("SUCCESS");
        hold(6, busy, "2 minutes");
        final UUID done = row("NOT_SHARED");
        hold(7, done, "1 minute");
        final JdbcRunLock shortLock = new JdbcRunLock(client, Duration.ofSeconds(4), Duration.ofMillis(1),
                Duration.ofSeconds(1), "orphan-it-busy", System::nanoTime);
        final RunOutcome outcome;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement lockSlot = holder.prepareStatement(
                    "SELECT token_id FROM bulk_inflight WHERE token_id = ? FOR UPDATE")) {
                lockSlot.setInt(1, 6);
                lockSlot.executeQuery().close();
            }
            final RunLease lease = shortLock.acquire().orElseThrow();
            try {
                outcome = runner.run(lease);
            } finally {
                holder.rollback();
                shortLock.release(lease);
                client.sql("DELETE FROM bulk_job_lock").update();
            }
        }

        assertThat(outcome).as("the run goes on past the busy slot to its checks").isEqualTo(RunOutcome.COMPLETED);
        assertThat(slot(6)).as("the busy slot left as it was").containsEntry("hearing_id", busy)
                .containsEntry("taken", true);
        assertThat(free(7)).as("expected slot 7, after the busy one, free").isTrue();
        assertThat(FINISHED.get().slotsFreed()).as("only the slot freed counted as freed").isEqualTo(1);
        assertThat(FINISHED.get().carriedForward()).as("the busy slot carried forward").isEqualTo(1);

        assertThat(run(runner).slotsFreed()).as("the next run frees the slot once its lock is let go").isEqualTo(1);
        assertThat(free(6)).as("expected slot 6 free on the next run").isTrue();
    }

    // ---------------------------------------------------------------- helpers

    private static <T> T underLease(final Function<RunLease, T> call) {
        final RunLease lease = lock.acquire().orElseThrow();
        try {
            return call.apply(lease);
        } finally {
            lock.release(lease);
            client.sql("DELETE FROM bulk_job_lock").update();
        }
    }

    /**
     * Waits, polling every 20 ms for at most the patience, until the free given has returned or some session waits
     * on a lock: a free that skips a slot whose lock is held returns at once; one that waited on it would be seen
     * waiting.
     */
    private static void awaitDoneOrALockWait(final CompletableFuture<Boolean> freeing) {
        final long until = System.nanoTime() + PATIENCE.toNanos();
        while (!freeing.isDone()
                && client.sql("SELECT count(*) FROM pg_locks WHERE NOT granted").query(Long.class).single() == 0) {
            assertThat(System.nanoTime()).as("the free returned or a session waits on a lock").isLessThan(until);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
    }

    /**
     * Waits, polling the database clock every 20 ms, until it has passed the instant given. Called inside a
     * fenced change, each poll runs on the change's own connection (the transaction's), so the session is never
     * idle for long enough to meet its idle limit.
     */
    private static void awaitDatabaseClockPast(final Instant instant) {
        final OffsetDateTime at = OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
        while (!Boolean.TRUE.equals(client.sql("SELECT clock_timestamp() > :at").param("at", at)
                .query(Boolean.class).single())) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
    }
}

package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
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
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.GiveUpCheckRow;
import uk.gov.hmcts.cp.bulkresulting.reconcile.Park;
import uk.gov.hmcts.cp.bulkresulting.reconcile.TakenSlot;
import uk.gov.hmcts.cp.bulkresulting.reconcile.UnconfirmedRow;

/**
 * Reconcile's candidate reads (006 FR-007, FR-010; data-model.md, Timing and Columns used): every
 * UNCONFIRMED row in give-up-deadline order computed in SQL, each snapshot filled from the row and its
 * batch with the three flags on the database clock; the unverified give-ups last checked before the
 * run, least recently checked first; their count; and the taken slots, each with whether a live row
 * records it. Read only. No Spring context: one schema migrated by Flyway from V1. Every fixture is
 * synthetic.
 */
@Testcontainers
class JdbcReconcileStoreIT {

    private static final String SCHEMA = "reconcile_store";
    private static final Duration BUDGET = Duration.ofMinutes(30);
    private static final Duration EVENT_WAIT = Duration.ofSeconds(60);
    private static final Duration PERIOD = Duration.ofHours(24);
    /** The starting values' longest time between runs: interval 5 min and lease 255 s, so 155 runs in the period. */
    private static final Duration BETWEEN_RUNS = Duration.ofSeconds(555);
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777801");
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111801");
    private static final UUID BULK_1 = UUID.fromString("b0000000-0000-4000-8000-000000000801");
    private static final UUID BULK_2 = UUID.fromString("b0000000-0000-4000-8000-000000000802");
    private static final UUID BULK_3 = UUID.fromString("b0000000-0000-4000-8000-000000000803");
    private static final UUID BULK_4 = UUID.fromString("b0000000-0000-4000-8000-000000000804");
    private static final UUID BATCH_REF = UUID.fromString("c0000000-0000-4000-8000-000000000803");
    private static final UUID CASE = UUID.fromString("ca000000-0000-4000-8000-000000000801");
    private static final UUID D1 = UUID.fromString("d0000000-0000-4000-8000-000000000801");
    private static final UUID D2 = UUID.fromString("d0000000-0000-4000-8000-000000000802");
    private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000801");
    private static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000802");
    private static final LocalDate DAY = LocalDate.parse("2026-11-27");
    private static final String TARGETS = """
            [{"caseId": "%s", "defendants": [
              {"defendantId": "%s", "masterDefendantId": null, "offenceIds": ["%s"]},
              {"defendantId": "%s", "offenceIds": ["%s"]}]}]""".formatted(CASE, D1, O1, D2, O2);
    private static final String NOT_SHARED = "NOT_SHARED";
    private static final String UNVERIFIED = "UNVERIFIED";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static JdbcClient client;
    private static JdbcReconcileStore store;

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(SCHEMA).locations("classpath:db/migration").load().migrate();
        final String url = POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + SCHEMA;
        final DataSource dataSource = new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
        client = JdbcClient.create(dataSource);
        final DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        store = new JdbcReconcileStore(JdbcClient.create(dataSource), new TransactionTemplate(transactionManager), BUDGET,
                EVENT_WAIT, PERIOD, Duration.ofSeconds(1), Duration.ofSeconds(5), new RunFence(JdbcClient.create(dataSource),
                        ReconcileConfiguration.fenceTransactions(transactionManager), System::nanoTime),
                new NoOpPipelineObserver(), 10);
    }

    @BeforeEach
    void empty() {
        client.sql("UPDATE bulk_resulting_hearing SET inflight_slot = NULL").update();
        client.sql("UPDATE bulk_inflight SET hearing_id = NULL, bulk_id = NULL, taken_at = NULL").update();
        for (final String table : List.of("bulk_draft_owner", "bulk_resulting_hearing", "bulk_resulting")) {
            client.sql("DELETE FROM " + table).update();
        }
        batch(BULK_1, null, 1);
        batch(BULK_2, null, 1);
        batch(BULK_3, BATCH_REF, 2);
    }

    // ---------------------------------------------------------------- seeding

    private static void batch(final UUID bulkId, final UUID batchRef, final int templateLines) {
        client.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode, batch_ref)
                        VALUES (:b, :u, 'hash', :c, :d, :d, CAST(:t AS jsonb), 'NOT_PRESENT',
                                CAST('{"firstName": "Synthetic"}' AS jsonb), 'IN_PROGRESS', 3, 'enforce', :r)""")
                .param("b", bulkId).param("u", SUBMITTER).param("c", COURT).param("d", DAY)
                .param("t", "[" + String.join(", ", Collections.nCopies(templateLines, "{}")) + "]")
                .param("r", batchRef).update();
    }

    /** An UNCONFIRMED row with F and L given as SQL expressions on now(). */
    private static UUID unconfirmed(final UUID bulkId, final String first, final String last) {
        final UUID hearing = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, first_unconfirmed_at, last_unconfirmed_at,
                                                            row_version)
                        VALUES (:b, :h, 'UNCONFIRMED', 'SHARE_SENT', 1, 2, CAST(:targets AS jsonb), %s, %s, 3)"""
                        .formatted(first, last))
                .param("b", bulkId).param("h", hearing).param("targets", TARGETS).update();
        return hearing;
    }

    private static UUID hearingId(final String suffix) {
        return UUID.fromString("a0000000-0000-4000-8000-000000000" + suffix);
    }

    private static Instant column(final UUID hearing, final String column) {
        return client.sql("SELECT " + column + " FROM bulk_resulting_hearing WHERE hearing_id = :h")
                .param("h", hearing).query(OffsetDateTime.class).single().toInstant();
    }

    private static Instant databaseNow() {
        return client.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
    }

    // ---------------------------------------------------------------- UNCONFIRMED

    @Test
    @DisplayName("unconfirmed: every UNCONFIRMED row in D order (computed in SQL), then bulk_id, hearing_id")
    void unconfirmed_should_list_every_unconfirmed_row_in_deadline_order() {
        final UUID late = unconfirmed(BULK_1, "now() - interval '10 minutes'", "now() - interval '30 seconds'");
        final UUID overdue = unconfirmed(BULK_1, "now() - interval '31 minutes'", "now() - interval '31 minutes'");
        final UUID again = unconfirmed(BULK_2, "now() - interval '40 minutes'", "now() - interval '20 seconds'");
        final UUID nearly = unconfirmed(BULK_2, "now() - interval '29 minutes 30 seconds'",
                "now() - interval '29 minutes 30 seconds'");
        final UUID tieSecond = hearingId("812");
        final UUID tieFirst = hearingId("811");
        final UUID tieOtherBatch = hearingId("810");
        for (final UUID[] tie : new UUID[][] {{BULK_1, tieSecond}, {BULK_2, tieOtherBatch}, {BULK_1, tieFirst}}) {
            client.sql("""
                            INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, read_targets,
                                                                first_unconfirmed_at, last_unconfirmed_at, row_version)
                            VALUES (:b, :h, 'UNCONFIRMED', 'DRAFT_SENT', 1, CAST('[]' AS jsonb),
                                    TIMESTAMPTZ '2026-01-01 00:00:00+00', TIMESTAMPTZ '2026-01-01 00:00:00+00', 1)""")
                    .param("b", tie[0]).param("h", tie[1]).update();
        }
        final UUID fallback = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, read_targets,
                                                            updated_at, row_version)
                        VALUES (:b, :h, 'UNCONFIRMED', 'SHARE_SENT', 1, CAST('[]' AS jsonb),
                                now() - interval '45 minutes', 1)""")
                .param("b", BULK_3).param("h", fallback).update();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, row_version)
                        VALUES (:b, :h1, 'IN_PROGRESS', 'SHARE_SENT', 1, 1), (:b, :h2, 'NOT_SHARED', 'SHARE_SENT', 1, 1),
                               (:b, :h3, 'SUCCESS', 'SHARE_SENT', 1, 1)""")
                .param("b", BULK_3).param("h1", UUID.randomUUID()).param("h2", UUID.randomUUID())
                .param("h3", UUID.randomUUID()).update();

        final List<UnconfirmedRow> rows = store.unconfirmed();

        assertThat(rows.stream().map(UnconfirmedRow::hearingId).toList())
                .as("expected 8 rows in deadline order")
                .containsExactly(tieFirst, tieSecond, tieOtherBatch, fallback, overdue, nearly, again, late);
        assertThat(rows.stream().map(row -> List.of(row.settleDelayPassed(), row.budgetEnded(), row.deadlinePassed()))
                .toList()).as("settle delay passed, budget ended, deadline passed").containsExactly(
                        List.of(true, true, true), List.of(true, true, true), List.of(true, true, true),
                        List.of(true, true, true), List.of(true, true, true), List.of(true, false, false),
                        List.of(false, true, false), List.of(false, false, false));
        final UnconfirmedRow fell = rows.get(3);
        assertThat(fell.firstUnconfirmedAt()).as("F falls back to updated_at").isEqualTo(column(fallback, "updated_at"));
        assertThat(fell.lastUnconfirmedAt()).as("L falls back to updated_at").isEqualTo(column(fallback, "updated_at"));
    }

    @Test
    @DisplayName("unconfirmed: each snapshot fills every field from the row and its batch")
    void unconfirmed_should_fill_every_field_of_the_snapshot() {
        final UUID hearing = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, confirmed_defendant_ids, share_correlation_ids,
                                                            command_correlation_id, failure_code, failure_detail,
                                                            resumed_at, first_unconfirmed_at, last_unconfirmed_at,
                                                            row_version)
                        VALUES (:b, :h, 'UNCONFIRMED', 'ATTENDANCE_SENT', 2, 4, CAST(:targets AS jsonb), ARRAY[:d1]::uuid[],
                                '{}', 'synthetic-attendance', 'CONFLICT_PENDING', 'step=attendance;attempt=2',
                                now() - interval '20 minutes', now() - interval '31 minutes',
                                now() - interval '25 minutes', 7)""")
                .param("b", BULK_3).param("h", hearing).param("targets", TARGETS).param("d1", D1).update();
        client.sql("INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id) "
                + "VALUES (:h, :d, 5, :b)").param("h", hearing).param("d", DAY).param("b", BULK_3).update();

        final List<UnconfirmedRow> rows = store.unconfirmed();

        assertThat(rows).as("expected 1 row").hasSize(1);
        assertThat(rows.getFirst()).isEqualTo(new UnconfirmedRow(BULK_3, BATCH_REF, hearing, 7,
                Step.ATTENDANCE_SENT, 2, 4, Set.of(O1, O2), List.of(D1), false, "synthetic-attendance",
                Park.CONFLICT_PENDING, "step=attendance;attempt=2", column(hearing, "resumed_at"),
                column(hearing, "first_unconfirmed_at"), column(hearing, "last_unconfirmed_at"), SUBMITTER, DAY, 2,
                true, true, true, true));
    }

    @Test
    @DisplayName("unconfirmed: a null step and read_targets read as none; no defendant confirmed is an empty list")
    void unconfirmed_should_read_null_columns_as_none() {
        final UUID hearing = UUID.randomUUID();
        // confirmed_defendant_ids is NOT NULL (its default, the empty array, stands for none confirmed).
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, read_targets,
                                                            first_unconfirmed_at, last_unconfirmed_at, row_version)
                        VALUES (:b, :h, 'UNCONFIRMED', NULL, 1, NULL, now(), now(), 1)""")
                .param("b", BULK_1).param("h", hearing).update();

        final List<UnconfirmedRow> rows = store.unconfirmed();

        assertThat(rows).as("expected 1 row").hasSize(1);
        assertThat(rows.getFirst().step()).as("no step").isNull();
        assertThat(rows.getFirst().targetOffenceIds()).as("no targets").isEmpty();
        assertThat(rows.getFirst().confirmedDefendantIds()).as("no confirmed defendants").isEmpty();
    }

    @Test
    @DisplayName("unconfirmed: the ownership flag names this batch at version_read + 1 only; shares and parks read")
    void unconfirmed_should_read_the_ownership_flag_the_share_ids_and_the_park() {
        final UUID otherVersion = unconfirmed(BULK_1, "now()", "now()");
        final UUID otherBatch = unconfirmed(BULK_2, "now()", "now()");
        client.sql("UPDATE bulk_resulting_hearing SET share_correlation_ids = ARRAY['synthetic-share'], "
                + "failure_code = 'ALL_TARGETS_SHARED_PENDING' WHERE hearing_id = :h").param("h", otherVersion).update();
        client.sql("INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id) "
                + "VALUES (:h1, :d, 4, :b1), (:h2, :d, 3, :b1)")
                .param("h1", otherVersion).param("h2", otherBatch).param("d", DAY).param("b1", BULK_1).update();

        final List<UnconfirmedRow> rows = store.unconfirmed();

        assertThat(rows).as("expected 2 rows").hasSize(2);
        final UnconfirmedRow first = rows.stream().filter(row -> row.hearingId().equals(otherVersion)).findFirst()
                .orElseThrow();
        final UnconfirmedRow second = rows.stream().filter(row -> row.hearingId().equals(otherBatch)).findFirst()
                .orElseThrow();
        assertThat(first.ownedAtNextVersion()).as("a record at another version").isFalse();
        assertThat(second.ownedAtNextVersion()).as("a record naming another batch").isFalse();
        assertThat(first.shareSent()).isTrue();
        assertThat(first.park()).isEqualTo(Park.ALL_TARGETS_SHARED_PENDING);
        assertThat(second.shareSent()).isFalse();
        assertThat(second.park()).isEqualTo(Park.NONE);
        assertThat(second.batchRef()).isNull();
        assertThat(second.templateLineCount()).isEqualTo(1);
    }

    /** A batch whose template is a JSON object, not an array, which 003's FR-028 lets through. */
    private static void objectTemplateBatch() {
        client.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode, batch_ref)
                        VALUES (:b, :u, 'hash', :c, :d, :d, CAST('{"lines": []}' AS jsonb), 'NOT_PRESENT',
                                CAST('{"firstName": "Synthetic"}' AS jsonb), 'IN_PROGRESS', 1, 'enforce', NULL)""")
                .param("b", BULK_4).param("u", SUBMITTER).param("c", COURT).param("d", DAY).update();
    }

    @Test
    @DisplayName("unconfirmed: a batch template that is not a JSON array gives a null line count, never 0; other rows still read")
    void unconfirmed_should_read_a_non_array_template_as_no_line_count() {
        objectTemplateBatch();
        final UUID odd = unconfirmed(BULK_4, "now()", "now()");
        final UUID usual = unconfirmed(BULK_1, "now()", "now()");
        final AtomicReference<List<UnconfirmedRow>> rows = new AtomicReference<>();

        final Throwable thrown = catchThrowable(() -> rows.set(store.unconfirmed()));

        assertThat(thrown).as("unconfirmed still reads every row").isNull();
        assertThat(rows.get().stream().map(row -> Arrays.asList(row.hearingId(), row.templateLineCount()))
                .toList()).as("each row's template line count").containsExactlyInAnyOrder(
                        Arrays.asList(odd, null), Arrays.asList(usual, 1));
    }

    @Test
    @DisplayName("giveUpChecks: a batch template that is not a JSON array gives a null line count; other checks still read")
    void give_up_checks_should_read_a_non_array_template_as_no_line_count() {
        objectTemplateBatch();
        final UUID usual = givenUp(UNVERIFIED, NOT_SHARED, "now() - interval '2 hours'", "now() - interval '2 hours'");
        final UUID odd = givenUp(UNVERIFIED, NOT_SHARED, "now() - interval '3 hours'", "now() - interval '3 hours'");
        client.sql("UPDATE bulk_resulting_hearing SET bulk_id = :b WHERE hearing_id = :h").param("b", BULK_4)
                .param("h", odd).update();
        final Instant runStart = databaseNow();
        final AtomicReference<List<GiveUpCheckRow>> checks = new AtomicReference<>();

        final Throwable thrown = catchThrowable(() -> checks.set(store.giveUpChecks(runStart, 10)));

        assertThat(thrown).as("giveUpChecks still reads every check").isNull();
        assertThat(checks.get().stream().map(row -> Arrays.asList(row.hearingId(), row.templateLineCount()))
                .toList()).as("each check's template line count").containsExactly(
                        Arrays.asList(odd, null), Arrays.asList(usual, 2));
    }

    // ---------------------------------------------------------------- give-up checks

    private static UUID givenUp(final String check, final String status, final String givenUpAt, final String checkedAt) {
        final UUID hearing = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, command_correlation_id, failure_code,
                                                            failure_detail, given_up_at, give_up_check,
                                                            give_up_checked_at, row_version)
                        VALUES (:b, :h, :s, 'SHARE_SENT', 1, 2, CAST(:targets AS jsonb), 'synthetic-share',
                                'OUTCOME_NOT_CONFIRMED', 'CONFLICT_PENDING', %s, :c, %s, 5)"""
                        .formatted(givenUpAt, checkedAt))
                .param("b", BULK_3).param("h", hearing).param("s", status).param("targets", TARGETS)
                .param("c", check).update();
        return hearing;
    }

    @Test
    @DisplayName("giveUpChecks: UNVERIFIED NOT_SHARED rows checked before the run, least recently checked first")
    void give_up_checks_should_be_the_unverified_ones_checked_before_the_run_least_recently_first() {
        final UUID third = givenUp(UNVERIFIED, NOT_SHARED, "now() - interval '1 hour'", "now() - interval '1 hour'");
        final UUID first = givenUp(UNVERIFIED, NOT_SHARED, "now() - interval '23 hours'", "now() - interval '3 hours'");
        final UUID second = givenUp(UNVERIFIED, NOT_SHARED, "now() - interval '2 hours'", "now() - interval '2 hours'");
        givenUp("VERIFIED", NOT_SHARED, "now() - interval '5 hours'", "now() - interval '5 hours'");
        givenUp(UNVERIFIED, "SUCCESS", "now() - interval '6 hours'", "now() - interval '6 hours'");
        final Instant runStart = databaseNow();
        givenUp(UNVERIFIED, NOT_SHARED, "now() - interval '4 hours'", "clock_timestamp() + interval '1 second'");

        final List<GiveUpCheckRow> two = store.giveUpChecks(runStart, 2);
        final List<GiveUpCheckRow> all = store.giveUpChecks(runStart, 10);

        assertThat(two.stream().map(GiveUpCheckRow::hearingId).toList()).as("expected 2 checks, least recent first")
                .containsExactly(first, second);
        assertThat(all.stream().map(GiveUpCheckRow::hearingId).toList()).as("expected 3 checks")
                .containsExactly(first, second, third);
        assertThat(all.stream().map(GiveUpCheckRow::periodEnded).toList()).containsExactly(false, false, false);
        assertThat(all.getFirst()).isEqualTo(new GiveUpCheckRow(BULK_3, BATCH_REF, first, 5, Step.SHARE_SENT, 1,
                Set.of(O1, O2), "synthetic-share", "CONFLICT_PENDING", column(first, "given_up_at"),
                column(first, "give_up_checked_at"), SUBMITTER, DAY, 2, false));
    }

    @Test
    @DisplayName("giveUpChecks: a give-up whose period has ended is left out and does not use up the limit")
    void give_up_checks_should_leave_out_ended_periods_before_the_limit() {
        givenUp(UNVERIFIED, NOT_SHARED, "now() - interval '25 hours'", "now() - interval '25 hours'");
        givenUp(UNVERIFIED, NOT_SHARED, "now() - interval '24 hours'", "now() - interval '4 hours'");
        final UUID first = givenUp(UNVERIFIED, NOT_SHARED, "now() - interval '23 hours'", "now() - interval '3 hours'");
        final UUID second = givenUp(UNVERIFIED, NOT_SHARED, "now() - interval '2 hours'", "now() - interval '2 hours'");
        final Instant runStart = databaseNow();

        assertThat(store.giveUpChecks(runStart, 2).stream().map(GiveUpCheckRow::hearingId).toList())
                .as("the limit is spent on live give-ups only").containsExactly(first, second);
        assertThat(store.giveUpChecks(runStart, 10).stream().map(GiveUpCheckRow::hearingId).toList())
                .as("no ended give-up within a larger limit").containsExactly(first, second);
    }

    /** A give-up not read since it was given up the given interval ago. */
    private static void unread(final String ago) {
        final String givenUpAt = "now() - interval '%s'".formatted(ago);
        givenUp(UNVERIFIED, NOT_SHARED, givenUpAt, givenUpAt);
    }

    @Test
    @DisplayName("checksNeeded: an unread give-up's place counts every live one ahead of it, over the whole runs left "
            + "to it; ended periods and other states are left out, and one already read asks for nothing itself")
    void checks_needed_should_be_sized_from_the_unread_give_ups_and_their_runs_left() {
        unread("25 hours");
        unread("24 hours 1 minute");
        for (int number = 0; number < 4; number++) {
            givenUp(UNVERIFIED, NOT_SHARED, "now() - interval '23 hours 50 minutes'",
                    "now() - interval '23 hours 45 minutes'");
        }
        givenUp("VERIFIED", NOT_SHARED, "now() - interval '23 hours 50 minutes'", "now() - interval '23 hours 50 minutes'");
        givenUp("EXPIRED", NOT_SHARED, "now() - interval '23 hours 50 minutes'", "now() - interval '23 hours 50 minutes'");
        givenUp(UNVERIFIED, "SUCCESS", "now() - interval '23 hours 50 minutes'", "now() - interval '23 hours 50 minutes'");
        // 1,600 s left: 2 whole runs, behind the four read ones, so 5 / 2, rounded up.
        unread("23 hours 33 minutes 20 seconds");
        // An hour left: 6 runs, sixth and seventh in the queue.
        unread("23 hours");
        unread("23 hours");

        assertThat(store.checksNeeded(BETWEEN_RUNS)).as("ceil(5 / 2)").isEqualTo(3);
    }

    @Test
    @DisplayName("checksNeeded: 0 with no give-up, and with every one already read since it was given up")
    void checks_needed_should_be_none_when_every_give_up_has_been_read() {
        assertThat(store.checksNeeded(BETWEEN_RUNS)).as("no give-up").isZero();

        givenUp(UNVERIFIED, NOT_SHARED, "now() - interval '23 hours 59 minutes'", "now() - interval '1 hour'");
        givenUp(UNVERIFIED, NOT_SHARED, "now() - interval '2 hours'", "now() - interval '1 hour'");

        assertThat(store.checksNeeded(BETWEEN_RUNS)).as("all read").isZero();
    }

    @Test
    @DisplayName("checksNeeded: staggered give-ups: the longer queue behind a nearly ended one asks for the most")
    void checks_needed_should_be_the_most_any_unread_give_up_asks_for() {
        unread("23 hours 59 minutes");
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, failure_code,
                                                            given_up_at, give_up_check, give_up_checked_at, row_version)
                        SELECT :b, gen_random_uuid(), 'NOT_SHARED', 'SHARE_SENT', 1, 'OUTCOME_NOT_CONFIRMED',
                               now() - interval '1 hour', 'UNVERIFIED', now() - interval '1 hour', 5
                        FROM generate_series(1, 400)""").param("b", BULK_3).update();

        assertThat(store.checksNeeded(BETWEEN_RUNS)).as("ceil(401 / 149)").isEqualTo(3);
    }

    @Test
    @DisplayName("checksNeeded: a give-up with less than one run left is due on this run")
    void checks_needed_should_give_at_least_one_run_to_each() {
        unread("23 hours 59 minutes");
        unread("23 hours 58 minutes");
        unread("23 hours 57 minutes");

        assertThat(store.checksNeeded(BETWEEN_RUNS)).as("all three now").isEqualTo(3);
    }
    // ---------------------------------------------------------------- slots

    @Test
    @DisplayName("takenSlots: every taken slot by number, with whether a PENDING or IN_PROGRESS row records it")
    void taken_slots_should_list_every_taken_slot_with_whether_a_live_row_records_it() {
        final UUID live = UUID.randomUUID();
        final UUID finished = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, row_version)
                        VALUES (:b, :live, 'IN_PROGRESS', 'SHARE_SENT', 1, 1), (:b, :done, 'SUCCESS', 'SHARE_SENT', 1, 1)""")
                .param("b", BULK_1).param("live", live).param("done", finished).update();
        client.sql("UPDATE bulk_inflight SET hearing_id = :h, bulk_id = :b, taken_at = now() - interval '2 hours' "
                + "WHERE token_id = 5").param("h", finished).param("b", BULK_1).update();
        client.sql("UPDATE bulk_inflight SET hearing_id = :h, bulk_id = :b, taken_at = now() - interval '3 hours' "
                + "WHERE token_id = 2").param("h", live).param("b", BULK_1).update();
        client.sql("UPDATE bulk_resulting_hearing SET inflight_slot = 2 WHERE hearing_id = :h").param("h", live).update();
        final Instant takenTwo = client.sql("SELECT taken_at FROM bulk_inflight WHERE token_id = 2")
                .query(OffsetDateTime.class).single().toInstant();
        final Instant takenFive = client.sql("SELECT taken_at FROM bulk_inflight WHERE token_id = 5")
                .query(OffsetDateTime.class).single().toInstant();

        assertThat(store.takenSlots()).as("expected the 2 taken slots").containsExactly(
                new TakenSlot(2, live, BULK_1, takenTwo, true),
                new TakenSlot(5, finished, BULK_1, takenFive, false));
    }
}

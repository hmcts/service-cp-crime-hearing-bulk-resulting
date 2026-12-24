package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.batch.BatchStateRepository;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcBatchStore;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcBulkDraftVersions;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcDraftOwners;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcHearingRows;
import uk.gov.hmcts.cp.bulkresulting.batch.OutcomeRollup;
import uk.gov.hmcts.cp.bulkresulting.events.Decision;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEventKey;
import uk.gov.hmcts.cp.bulkresulting.events.persistence.JdbcOutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpOutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.pipeline.FinalOutcome;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchSnapshot;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;
import uk.gov.hmcts.cp.bulkresulting.submit.NewBatch;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.Submission;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitResult;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitterProfile;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;

/**
 * 006's V5 (data-model.md, Flyway V5; constitution Principle VIII): applied over V1 to V4 with rows
 * present, every row and slot kept, the four new columns empty, the lease table empty and the two
 * partial indexes present; the previous release's statements (003's take, 004's claim and final move,
 * 005's park and the search's snapshot) run unchanged at V5, their writes never refused by the cutoff
 * check; and the cutoff check refusing at commit, with {@code BR001}, a write whose transaction set
 * {@code bulkresulting.run_cutoff} in the past, on the hearing row and on the slot, and a write whose cutoff
 * passes between the write and the commit (the check reads the database clock at commit, not the
 * transaction's start). The lease table's columns and primary key are asserted. No Spring context:
 * each case migrates a schema of its own from V1 on one PostgreSQL server. Every fixture is synthetic.
 */
@Testcontainers
class MigrationV5IT {

    private static final UUID USER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000501");
    private static final LocalDate DAY = LocalDate.parse("2026-12-01");
    private static final String STATUS = "status";
    private static final String CUTOFF_REFUSED = "BR001";
    private static final String TO_V4 = "4";
    /** The tables V1 to V4 created, each read back whole. */
    private static final List<String> V4_TABLES = List.of("bulk_resulting", "bulk_resulting_hearing",
            "bulk_inflight", "bulk_draft_owner", "bulk_event_inbox");
    private static final List<String> V5_ROW_COLUMNS = List.of("resumed_at", "given_up_at", "give_up_check",
            "give_up_checked_at");
    private static final TemplateLine LINE = new TemplateLine(UUID.fromString("10000000-0000-4000-8000-000000000001"),
            List.of(), UUID.fromString("20000000-0000-4000-8000-000000000001"), "WDN", "Synthetic withdrawn",
            ResultLevel.OFFENCE, "F", null, null, List.of());

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    // ---------------------------------------------------------------- helpers

    private static Flyway flyway(final String schema, final String target) {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).locations("classpath:db/migration").target(target).load();
    }

    private static String url(final String schema) {
        return POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + schema;
    }

    private static DataSource dataSource(final String schema) {
        return new DriverManagerDataSource(url(schema), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static Connection connection(final String schema) throws SQLException {
        return DriverManager.getConnection(url(schema), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static List<String> applied(final JdbcClient client) {
        return client.sql("""
                        SELECT version || ':' || success FROM flyway_schema_history
                        WHERE version IS NOT NULL ORDER BY installed_rank""").query(String.class).list();
    }

    /** Each row of the table as JSON, without the columns named, in a stable order. */
    private static List<String> rowsWithout(final JdbcClient client, final String table, final List<String> columns) {
        final String minus = columns.stream().map(column -> " - '" + column + "'").collect(Collectors.joining());
        return client.sql("SELECT (to_jsonb(t)" + minus + ")::text FROM " + table + " t ORDER BY 1")
                .query(String.class).list();
    }

    private static int count(final JdbcClient client, final String query) {
        return client.sql(query).query(Integer.class).single();
    }

    private static JdbcBatchStore store(final DataSource dataSource) {
        return new JdbcBatchStore(JdbcClient.create(dataSource),
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)),
                new JdbcBatchStore.Timeouts("2s", "5s", "10s"));
    }

    private static NewBatch newBatch(final UUID bulkId, final List<UUID> hearings) {
        return new NewBatch(new Submission(bulkId, COURT, DAY, hearings, List.of(LINE), AttendanceType.NOT_PRESENT),
                USER, "hash-" + bulkId, new SubmitterProfile(USER, "Synthetic", "Clerk"),
                TemplateValidationMode.ENFORCE, UUID.randomUUID(),
                hearings.stream().collect(Collectors.toMap(hearing -> hearing, hearing -> List.of(UUID.randomUUID()))));
    }

    private static Map<String, Object> row(final JdbcClient client, final UUID hearing) {
        return client.sql("""
                        SELECT status, step, failure_code, inflight_slot, claim_token IS NULL AS unclaimed
                        FROM bulk_resulting_hearing WHERE bulk_id = :b AND hearing_id = :h""")
                .param("b", BULK).param("h", hearing).query().singleRow();
    }

    private static String saveId(final UUID hearing) {
        return BULK + ":" + hearing + ":" + DAY + ":1:save";
    }

    /** Seeds one batch and the rows of the four kinds V5 must keep: in flight, parked, shared, owned. */
    private static void seedAtV4(final JdbcClient client, final UUID inFlight, final UUID parked, final UUID shared) {
        client.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, done_count, template_validation_mode, batch_ref)
                        VALUES (:b, :u, 'hash', :c, :d, :d, CAST('[]' AS jsonb), 'NOT_PRESENT',
                                CAST('{"firstName": "Synthetic"}' AS jsonb), 'IN_PROGRESS', 3, 1, 'enforce',
                                gen_random_uuid())""")
                .param("b", BULK).param("u", USER).param("c", COURT).param("d", DAY).update();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, read_targets,
                                                            version_read, next_attempt_at, command_correlation_id,
                                                            share_correlation_ids, claim_owner, claim_token,
                                                            claim_expires_at, claim_deadline_at, attempts,
                                                            step_started_at, row_version)
                        VALUES (:b, :h, 'IN_PROGRESS', 'SHARE_SENT', 1, CAST('[]' AS jsonb), 3, now(), 'synthetic-share',
                                ARRAY['synthetic-share'], 'worker-v4', gen_random_uuid(), now() + interval '2 minutes',
                                now() + interval '90 seconds', 1, now(), 7)""")
                .param("b", BULK).param("h", inFlight).update();
        client.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = 1")
                .param("b", BULK).param("h", inFlight).update();
        client.sql("UPDATE bulk_resulting_hearing SET inflight_slot = 1 WHERE hearing_id = :h").param("h", inFlight)
                .update();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, version_read,
                                                            read_targets, command_correlation_id, failure_code,
                                                            failure_detail, first_unconfirmed_at, last_unconfirmed_at,
                                                            row_version)
                        VALUES (:b, :h, 'UNCONFIRMED', 'DRAFT_SENT', 1, 2, CAST('[]' AS jsonb), 'synthetic-save',
                                'CONFLICT_PENDING', 'step=save;attempt=1;event=manage-results-failed',
                                now() - interval '10 minutes', now() - interval '5 minutes', 4)""")
                .param("b", BULK).param("h", parked).update();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, shared_by,
                                                            shared_at, row_version)
                        VALUES (:b, :h, 'SUCCESS', 'SHARE_SENT', 1, :u, now(), 9)""")
                .param("b", BULK).param("h", shared).param("u", USER).update();
        client.sql("INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id) "
                + "VALUES (:h, :d, 4, :b)").param("h", shared).param("d", DAY).param("b", BULK).update();
    }

    // ---------------------------------------------------------------- V5 over V1 to V4

    @Test
    @DisplayName("V5 over V1 to V4 with rows present: every row and slot kept, the new columns and lease table empty")
    void v5_over_v4_with_rows_present_should_keep_every_row_and_add_only_empty_columns() {
        final String schema = "upgrade_v4_v5";
        flyway(schema, TO_V4).migrate();
        final JdbcClient client = JdbcClient.create(dataSource(schema));
        assertThat(applied(client)).containsExactly("1:true", "2:true", "3:true", "4:true");
        final UUID inFlight = UUID.randomUUID();
        final UUID parked = UUID.randomUUID();
        final UUID shared = UUID.randomUUID();
        seedAtV4(client, inFlight, parked, shared);
        final Map<String, List<String>> before = V4_TABLES.stream()
                .collect(Collectors.toMap(table -> table, table -> rowsWithout(client, table, List.of())));

        flyway(schema, "latest").migrate();

        assertThat(applied(client)).as("V5 applied after V1 to V4")
                .startsWith("1:true", "2:true", "3:true", "4:true", "5:true");
        for (final String table : V4_TABLES) {
            assertThat(rowsWithout(client, table, V5_ROW_COLUMNS)).as(table + " unchanged").isEqualTo(before.get(table));
        }
        assertThat(count(client, """
                SELECT count(*) FROM bulk_resulting_hearing
                WHERE resumed_at IS NULL AND given_up_at IS NULL AND give_up_check IS NULL
                  AND give_up_checked_at IS NULL""")).as("the four new columns empty on every row").isEqualTo(3);
        assertThat(count(client, "SELECT count(*) FROM bulk_job_lock")).as("the lease table empty").isZero();
        assertThat(client.sql("""
                        SELECT column_name || ' ' || data_type || COALESCE('(' || character_maximum_length || ')', '')
                               || ' ' || is_nullable
                        FROM information_schema.columns
                        WHERE table_schema = current_schema() AND table_name = 'bulk_job_lock'
                        ORDER BY ordinal_position""").query(String.class).list()).as("the lease table's columns")
                .containsExactly("name character varying(64) NO", "lock_until timestamp with time zone NO",
                        "locked_at timestamp with time zone NO", "locked_by character varying(255) NO");
        assertThat(client.sql("""
                        SELECT string_agg(a.attname, ',' ORDER BY a.attnum)
                        FROM pg_constraint c
                        JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey)
                        WHERE c.conrelid = 'bulk_job_lock'::regclass AND c.contype = 'p'""").query(String.class)
                .single()).as("the lease table's primary key").isEqualTo("name");
        assertThat(row(client, inFlight)).containsEntry(STATUS, "IN_PROGRESS").containsEntry("inflight_slot", 1);
        assertThat(count(client, "SELECT count(*) FROM bulk_inflight WHERE token_id = 1 AND hearing_id IS NOT NULL"))
                .as("slot 1 still held").isEqualTo(1);
        assertThat(client.sql("""
                        SELECT indexname || ' ' || indexdef FROM pg_indexes
                        WHERE schemaname = current_schema()
                          AND indexname IN ('bulk_resulting_hearing_give_up_check_idx',
                                            'bulk_resulting_hearing_unconfirmed_idx')
                        ORDER BY indexname""").query(String.class).list())
                .as("the two partial indexes")
                .satisfiesExactly(
                        giveUp -> assertThat(giveUp).startsWith("bulk_resulting_hearing_give_up_check_idx ")
                                .contains("(give_up_checked_at)").contains("WHERE (give_up_check = 'UNVERIFIED'"),
                        unconfirmed -> assertThat(unconfirmed).startsWith("bulk_resulting_hearing_unconfirmed_idx ")
                                .contains("(bulk_id, hearing_id)").contains("WHERE (status = 'UNCONFIRMED'"));
    }

    // ---------------------------------------------------------------- the previous release's statements at V5

    @Test
    @DisplayName("At V5, 003's take, 004's claim and final move, 005's park and the search's snapshot run unchanged")
    void the_previous_releases_statements_should_run_unchanged_at_v5() {
        final String schema = "at_v5";
        flyway(schema, "latest").migrate();
        final DataSource dataSource = dataSource(schema);
        final JdbcClient client = JdbcClient.create(dataSource);
        final TransactionTemplate transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        assertThat(applied(client)).as("at V5").contains("5:true");
        final UUID finished = UUID.fromString("a0000000-0000-4000-8000-000000000051");
        final UUID parked = UUID.fromString("a0000000-0000-4000-8000-000000000052");
        final UUID claimed = UUID.fromString("a0000000-0000-4000-8000-000000000053");

        assertThat(store(dataSource).take(newBatch(BULK, List.of(finished, parked, claimed)))).as("003's take")
                .contains(new SubmitResult.Accepted(BULK, 3, List.of()));

        final JdbcHearingRows rows = new JdbcHearingRows(client, transactions, new JdbcHearingRows.Settings(
                Duration.ofMinutes(2), Duration.ofSeconds(90), Duration.ofMinutes(15), Duration.ofSeconds(5),
                Duration.ofSeconds(1), 10), new NoOpPipelineObserver(), new JdbcDraftOwners(client));
        final Map<UUID, PipelineRow> taken = rows.claim("worker-v4", 10, Set.of(BULK)).stream()
                .collect(Collectors.toMap(pipelineRow -> pipelineRow.ref().hearingId(), pipelineRow -> pipelineRow));
        assertThat(taken).as("004's claim, a slot each").containsOnlyKeys(finished, parked, claimed);
        assertThat(count(client, "SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL")).isEqualTo(3);
        final PipelineRow toFinish = taken.get(finished);
        assertThat(rows.finish(toFinish, toFinish.rowVersion(), FinalOutcome.WRONG_DATE, "step=read"))
                .as("004's final move").isTrue();
        assertThat(row(client, finished)).containsEntry(STATUS, "NOT_ELIGIBLE").containsEntry("failure_code",
                "WRONG_DATE").containsEntry("inflight_slot", null).containsEntry("unclaimed", true);

        client.sql("""
                        UPDATE bulk_resulting_hearing
                           SET step = 'DRAFT_SENT', version_read = 0, read_targets = CAST('[]' AS jsonb),
                               command_correlation_id = :c
                         WHERE bulk_id = :b AND hearing_id = :h""")
                .param("c", saveId(parked)).param("b", BULK).param("h", parked).update();
        final UUID eventId = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_event_inbox (event_id, event_name, correlation_id, bulk_id, hearing_id,
                                                      hearing_day, attempt, step)
                        VALUES (:e, 'public.hearing.manage-results-failed', :c, :b, :h, :d, 1, 'save')""")
                .param("e", eventId).param("c", saveId(parked)).param("b", BULK).param("h", parked).param("d", DAY)
                .update();
        final JdbcOutcomeTransactions outcomes = new JdbcOutcomeTransactions(client, transactions, Duration.ofMinutes(1),
                Duration.ofMinutes(1), new NoOpOutcomeEventObserver(), Clock.systemUTC(),
                new OutcomeRollup(client, new NoOpPipelineObserver()));
        assertThat(outcomes.applyOnce(new KeptEventKey(eventId, "public.hearing.manage-results-failed"),
                (event, state) -> new Decision.Park(state.rowVersion(), "CONFLICT_PENDING",
                        "step=save;attempt=1;event=manage-results-failed")))
                .as("005's park").isEqualTo(OutcomeTransactions.Result.DONE);
        assertThat(row(client, parked)).containsEntry(STATUS, "UNCONFIRMED")
                .containsEntry("failure_code", "CONFLICT_PENDING").containsEntry("inflight_slot", null);
        assertThat(count(client, "SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL"))
                .as("only the claimed row still holds a slot").isEqualTo(1);

        final BatchSnapshot snapshot = new BatchStateRepository(client, transactions, new JdbcBulkDraftVersions(client))
                .snapshot(Set.of(finished, parked, claimed), DAY, USER);
        assertThat(snapshot.inFlight()).as("the search's reads at V5").containsExactlyInAnyOrder(parked, claimed);
        assertThat(snapshot.labelled()).isEmpty();
        assertThat(snapshot.inFlightCount()).isEqualTo(2);
    }

    // ---------------------------------------------------------------- the cutoff check

    @Test
    @DisplayName("The cutoff check: no setting commits; a cutoff in the past is refused at commit with BR001")
    void a_write_should_be_refused_at_commit_only_when_its_transaction_set_a_cutoff_now_past() throws SQLException {
        final String schema = "cutoff_v5";
        flyway(schema, "latest").migrate();
        final DataSource dataSource = dataSource(schema);
        final JdbcClient client = JdbcClient.create(dataSource);
        final UUID hearing = UUID.fromString("a0000000-0000-4000-8000-000000000061");
        assertThat(store(dataSource).take(newBatch(BULK, List.of(hearing))))
                .contains(new SubmitResult.Accepted(BULK, 1, List.of()));
        final String onSlot = "UPDATE bulk_inflight SET owner = 'synthetic-%s' WHERE token_id = 2";
        final String pastCutoff = "SELECT set_config('bulkresulting.run_cutoff', "
                + "(clock_timestamp() - interval '1 second')::text, true)";
        final String futureCutoff = "SELECT set_config('bulkresulting.run_cutoff', "
                + "(clock_timestamp() + interval '1 minute')::text, true)";

        try (Connection connection = connection(schema); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);

            statement.execute(pastCutoff);
            updateRow(connection, "synthetic-refused", hearing);
            assertThatThrownBy(connection::commit).as("a cutoff past at commit, on the hearing row")
                    .isInstanceOfSatisfying(SQLException.class,
                            refused -> assertThat(refused.getSQLState()).isEqualTo(CUTOFF_REFUSED));
            connection.rollback();

            statement.execute(pastCutoff);
            statement.executeUpdate(onSlot.formatted("refused"));
            assertThatThrownBy(connection::commit).as("a cutoff past at commit, on the slot")
                    .isInstanceOfSatisfying(SQLException.class,
                            refused -> assertThat(refused.getSQLState()).isEqualTo(CUTOFF_REFUSED));
            connection.rollback();

            statement.execute(futureCutoff);
            updateRow(connection, "synthetic-before", hearing);
            statement.executeUpdate(onSlot.formatted("before"));
            assertThatCode(connection::commit).as("a cutoff still ahead at commit").doesNotThrowAnyException();
            assertThat(landed(client, hearing)).as("the write ahead of its cutoff landed, the refused ones did not")
                    .containsExactly(Optional.of("synthetic-before"), Optional.of("synthetic-before"));

            // The session's setting is now empty, not absent: a write that sets none queues no check.
            updateRow(connection, "synthetic-unset", hearing);
            statement.executeUpdate(onSlot.formatted("unset"));
            assertThatCode(connection::commit).as("no setting: committed whenever").doesNotThrowAnyException();
            assertThat(landed(client, hearing)).as("the write with no setting landed")
                    .containsExactly(Optional.of("synthetic-unset"), Optional.of("synthetic-unset"));
        }
    }

    @Test
    @DisplayName("The cutoff check reads the clock at commit: a cutoff 1 s ahead at the write, passed by the commit")
    void a_write_should_be_refused_when_its_cutoff_passes_between_the_write_and_the_commit() throws SQLException {
        final String schema = "cutoff_clock_v5";
        flyway(schema, "latest").migrate();
        final DataSource dataSource = dataSource(schema);
        final JdbcClient client = JdbcClient.create(dataSource);
        final UUID hearing = UUID.fromString("a0000000-0000-4000-8000-000000000062");
        assertThat(store(dataSource).take(newBatch(BULK, List.of(hearing))))
                .contains(new SubmitResult.Accepted(BULK, 1, List.of()));

        try (Connection connection = connection(schema); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT set_config('bulkresulting.run_cutoff', "
                    + "(clock_timestamp() + interval '1 second')::text, true)");
            updateRow(connection, "synthetic-late", hearing);
            statement.executeUpdate("UPDATE bulk_inflight SET owner = 'synthetic-late' WHERE token_id = 2");
            boolean ahead = false;
            try (ResultSet clock = statement.executeQuery("SELECT clock_timestamp() < "
                    + "current_setting('bulkresulting.run_cutoff')::timestamptz")) {
                if (clock.next()) {
                    ahead = clock.getBoolean(1);
                }
            }
            assertThat(ahead).as("the cutoff still ahead after the writes, so the commit is what passes it").isTrue();
            statement.execute("SELECT pg_sleep(1.1)");
            assertThatThrownBy(connection::commit).as("the cutoff passed before the commit, on the database clock")
                    .isInstanceOfSatisfying(SQLException.class,
                            refused -> assertThat(refused.getSQLState()).isEqualTo(CUTOFF_REFUSED));
            connection.rollback();
        }
        assertThat(landed(client, hearing)).as("the refused write did not land")
                .containsExactly(Optional.empty(), Optional.empty());
    }

    /** Sets the hearing row's {@code failure_detail} on the open transaction, the values bound as parameters. */
    private static void updateRow(final Connection connection, final String detail, final UUID hearing)
            throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE bulk_resulting_hearing SET failure_detail = ? WHERE hearing_id = ?")) {
            update.setString(1, detail);
            update.setObject(2, hearing);
            update.executeUpdate();
        }
    }

    /** The hearing row's {@code failure_detail} and slot 2's {@code owner}, in that order. */
    private static List<Optional<String>> landed(final JdbcClient client, final UUID hearing) {
        return List.of(client.sql("SELECT failure_detail FROM bulk_resulting_hearing WHERE hearing_id = :h")
                        .param("h", hearing).query(String.class).optional(),
                client.sql("SELECT owner FROM bulk_inflight WHERE token_id = 2").query(String.class).optional());
    }
}

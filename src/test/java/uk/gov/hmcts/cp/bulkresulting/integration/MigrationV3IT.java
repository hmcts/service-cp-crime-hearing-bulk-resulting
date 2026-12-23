package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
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
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchSnapshot;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;
import uk.gov.hmcts.cp.bulkresulting.submit.NewBatch;
import uk.gov.hmcts.cp.bulkresulting.submit.RecordedBatch;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.Submission;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitResult;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitterProfile;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;

/**
 * 004 FR-045 (data-model.md; constitution Principle VIII): V1, then V2, then V3 applied one after
 * another with rows present at each step, every earlier row and column kept and V3's columns at their
 * defaults, the row status check widened over every V1 value; then 003's statements, run by the
 * submit's own store as 003 released it (unchanged since), and the search's snapshot as released,
 * against a schema at V3 with 004's rows in it (a claimed row holding a slot), as an instance of the
 * previous release would run them beside one of this release. No Spring context: each case migrates a
 * schema of its own on one PostgreSQL server. Every fixture is synthetic.
 */
@Testcontainers
class MigrationV3IT {

    private static final Pattern QUOTED = Pattern.compile("'([^']+)'");
    private static final UUID USER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID V1_BULK = UUID.fromString("b0000000-0000-4000-8000-000000000101");
    private static final UUID V2_BULK = UUID.fromString("b0000000-0000-4000-8000-000000000102");
    private static final UUID OTHER_BULK = UUID.fromString("b0000000-0000-4000-8000-000000000109");
    private static final LocalDate DAY = LocalDate.parse("2026-12-01");
    private static final String STATUS = "status";
    /** The row statuses V1 admits; V3 widens the check to these and VALIDATION_FAILED. */
    private static final List<String> V1_STATUSES = List.of("PENDING", "IN_PROGRESS", "UNCONFIRMED", "SUCCESS",
            "SHARED_ELSEWHERE", "NOT_ELIGIBLE", "DRAFT_IN_PROGRESS", "CONFLICT", "SLOTS_UNAVAILABLE",
            "TECHNICAL_FAILURE", "NOT_SHARED", "NOT_TAKEN");
    private static final List<String> V2_BATCH_COLUMNS = List.of("hearing_date", "template_validation_mode",
            "batch_ref");
    private static final List<String> V3_ROW_COLUMNS = List.of("claim_owner", "claim_token", "claim_expires_at",
            "claim_deadline_at", "attempts", "step_started_at", "inflight_slot", "command_correlation_id",
            "share_correlation_ids", "confirmed_defendant_ids", "repeat_used_correlation_id", "read_targets",
            "recheck_passed_at");
    private static final List<String> V3_SLOT_COLUMNS = List.of("bulk_id", "taken_at");
    private static final TemplateLine LINE = new TemplateLine(UUID.fromString("10000000-0000-4000-8000-000000000001"),
            List.of(), UUID.fromString("20000000-0000-4000-8000-000000000001"), "WDN", "Synthetic withdrawn",
            ResultLevel.OFFENCE, "F", null, null, List.of(new TemplatePrompt(
            UUID.fromString("30000000-0000-4000-8000-000000000001"), "reasonText", "Reason", "Synthetic", null)));

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    // ---------------------------------------------------------------- helpers

    private static Flyway flyway(final String schema, final String target) {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).locations("classpath:db/migration").target(target).load();
    }

    private static DataSource dataSource(final String schema) {
        return new DriverManagerDataSource(POSTGRES.getJdbcUrl()
                + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword());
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

    private static List<String> checkValues(final JdbcClient client, final String constraint) {
        final String definition = client.sql("""
                        SELECT pg_get_constraintdef(c.oid) FROM pg_constraint c
                        JOIN pg_namespace n ON n.oid = c.connamespace
                        WHERE c.conname = :c AND n.nspname = current_schema()""")
                .param("c", constraint).query(String.class).single();
        final Matcher matcher = QUOTED.matcher(definition);
        return matcher.results().map(result -> result.group(1)).toList();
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

    private static List<String> constraints(final JdbcClient client, final String table, final String type) {
        return client.sql("""
                        SELECT pg_get_constraintdef(c.oid) FROM pg_constraint c
                        JOIN pg_namespace n ON n.oid = c.connamespace
                        WHERE c.conrelid = CAST(:t AS regclass) AND c.contype = CAST(:k AS "char")
                          AND n.nspname = current_schema() ORDER BY 1""")
                .param("t", table).param("k", type).query(String.class).list();
    }

    private static void refused(final JdbcClient client, final String statement) {
        assertThatThrownBy(() -> client.sql(statement).update()).as(statement)
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private static Map<String, Object> row(final JdbcClient client, final UUID bulkId, final UUID hearing) {
        return client.sql("""
                        SELECT status, step, attempts, inflight_slot, claim_token IS NULL AS unclaimed,
                               cardinality(share_correlation_ids) AS share_ids,
                               cardinality(confirmed_defendant_ids) AS confirmed, next_attempt_at IS NOT NULL AS due,
                               taken_by_bulk_id
                        FROM bulk_resulting_hearing WHERE bulk_id = :b AND hearing_id = :h""")
                .param("b", bulkId).param("h", hearing).query().singleRow();
    }

    // ---------------------------------------------------------------- V1 -> V2 -> V3

    @Test
    @DisplayName("V1, V2 and V3 one after another with rows present: every row and column kept, V3's at defaults")
    void v1_then_v2_then_v3_with_rows_present_should_keep_every_row_and_add_only_defaulted_columns() {
        final String schema = "upgrade_v1_v3";
        flyway(schema, "1").migrate();
        final DataSource dataSource = dataSource(schema);
        final JdbcClient client = JdbcClient.create(dataSource);
        assertThat(applied(client)).containsExactly("1:true");
        final UUID leased = UUID.randomUUID();
        final UUID shared = UUID.randomUUID();
        final UUID notTaken = UUID.randomUUID();
        client.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    template, attendance_type, court_clerk, status, hearing_count,
                                                    done_count, not_taken_count)
                        VALUES (:b, :u, 'hash', :c, :d, CAST('[]' AS jsonb), 'NOT_PRESENT',
                                CAST('{"firstName": "Synthetic"}' AS jsonb), 'IN_PROGRESS', 3, 1, 1)""")
                .param("b", V1_BULK).param("u", USER).param("c", COURT).param("d", DAY).update();
        client.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, case_ids, status, step, version_read,
                                                            attempt, current_correlation_id, row_version, lease_owner,
                                                            lease_until, taken_by_bulk_id, shared_by, shared_at)
                        VALUES (:b, :leased, ARRAY[gen_random_uuid()], 'IN_PROGRESS', 'DRAFT_SENT', 2, 1,
                                gen_random_uuid(), 3, 'worker-v1', now() + interval '1 minute', NULL, NULL, NULL),
                               (:b, :shared, '{}', 'SUCCESS', 'SHARE_SENT', 4, 1, NULL, 6, NULL, NULL, NULL, :u, now()),
                               (:b, :notTaken, '{}', 'NOT_TAKEN', NULL, NULL, 0, NULL, 0, NULL, NULL, :other, NULL,
                                NULL)""")
                .param("b", V1_BULK).param("leased", leased).param("shared", shared).param("notTaken", notTaken)
                .param("u", USER).param("other", OTHER_BULK).update();
        final List<String> v1Batches = rowsWithout(client, "bulk_resulting", List.of());
        final List<String> v1Rows = rowsWithout(client, "bulk_resulting_hearing", List.of());
        final List<String> v1Slots = rowsWithout(client, "bulk_inflight", List.of());

        flyway(schema, "2").migrate();

        assertThat(applied(client)).containsExactly("1:true", "2:true");
        assertThat(rowsWithout(client, "bulk_resulting", V2_BATCH_COLUMNS)).as("V1's batch kept").isEqualTo(v1Batches);
        assertThat(rowsWithout(client, "bulk_resulting_hearing", List.of("next_attempt_at"))).as("V1's rows kept")
                .isEqualTo(v1Rows);
        assertThat(rowsWithout(client, "bulk_inflight", List.of())).as("V1's slots kept").isEqualTo(v1Slots);
        assertThat(client.sql("SELECT hearing_date || ':' || template_validation_mode || ':' || (batch_ref IS NULL) "
                + "FROM bulk_resulting").query(String.class).single()).isEqualTo(DAY + ":enforce:true");
        assertThat(client.sql("SELECT count(*) FROM bulk_resulting_hearing WHERE next_attempt_at IS NOT NULL")
                .query(Integer.class).single()).isZero();
        final SubmitResult taken = store(dataSource).take(newBatch(V2_BULK, List.of(leased, UUID.randomUUID())))
                .orElseThrow();
        assertThat(taken).as("003's take on V2: the hearing V1's row holds is not taken")
                .isEqualTo(new SubmitResult.Accepted(V2_BULK, 1, List.of(leased)));
        final List<String> v2Batches = rowsWithout(client, "bulk_resulting", List.of());
        final List<String> v2Rows = rowsWithout(client, "bulk_resulting_hearing", List.of());
        final List<String> v2Slots = rowsWithout(client, "bulk_inflight", List.of());

        flyway(schema, "3").migrate();

        assertThat(applied(client)).containsExactly("1:true", "2:true", "3:true");
        assertThat(rowsWithout(client, "bulk_resulting", List.of())).as("every batch unchanged").isEqualTo(v2Batches);
        assertThat(rowsWithout(client, "bulk_resulting_hearing", V3_ROW_COLUMNS)).as("every row kept")
                .isEqualTo(v2Rows);
        assertThat(rowsWithout(client, "bulk_inflight", V3_SLOT_COLUMNS)).as("every slot kept").isEqualTo(v2Slots);
        assertThat(client.sql("""
                        SELECT count(*) FROM bulk_resulting_hearing
                        WHERE claim_owner IS NOT NULL OR claim_token IS NOT NULL OR claim_expires_at IS NOT NULL
                           OR claim_deadline_at IS NOT NULL OR attempts <> 0 OR step_started_at IS NOT NULL
                           OR inflight_slot IS NOT NULL OR command_correlation_id IS NOT NULL
                           OR share_correlation_ids <> '{}' OR confirmed_defendant_ids <> '{}'
                           OR repeat_used_correlation_id IS NOT NULL OR read_targets IS NOT NULL
                           OR recheck_passed_at IS NOT NULL""").query(Integer.class).single())
                .as("V3's row columns at their defaults").isZero();
        assertThat(client.sql("SELECT count(*) FROM bulk_inflight WHERE bulk_id IS NULL AND taken_at IS NULL")
                .query(Integer.class).single()).as("V1's 10 slots, V3's columns empty").isEqualTo(10);
        assertThat(client.sql("SELECT count(*) FROM bulk_draft_owner").query(Integer.class).single()).isZero();
        assertThat(checkValues(client, "bulk_resulting_hearing_status_check")).as("a widening of V1's check")
                .containsAll(V1_STATUSES).contains("VALIDATION_FAILED").hasSize(V1_STATUSES.size() + 1);
    }

    // ---------------------------------------------------------------- V3's constraints

    @Test
    @DisplayName("V3's draft-ownership record, claim, deadline and slot constraints, and the ownership read")
    void v3s_constraints_should_hold_and_the_ownership_record_should_be_read() {
        final String schema = "v3_constraints";
        flyway(schema, "3").migrate();
        final DataSource dataSource = dataSource(schema);
        final JdbcClient client = JdbcClient.create(dataSource);
        final UUID hearing = UUID.fromString("a0000000-0000-4000-8000-000000000031");
        final UUID other = UUID.fromString("a0000000-0000-4000-8000-000000000032");
        final UUID batch = UUID.fromString("b0000000-0000-4000-8000-000000000031");
        assertThat(store(dataSource).take(newBatch(batch, List.of(hearing, other))))
                .contains(new SubmitResult.Accepted(batch, 2, List.of()));

        // The draft-ownership record: keyed by the hearing day, a version of at least 1, no foreign key.
        assertThat(constraints(client, "bulk_draft_owner", "p")).containsExactly("PRIMARY KEY (hearing_id, hearing_day)");
        assertThat(constraints(client, "bulk_draft_owner", "c")).containsExactly("CHECK ((version_written >= 1))");
        assertThat(constraints(client, "bulk_draft_owner", "f")).as("no foreign key to the batch").isEmpty();
        client.sql("INSERT INTO bulk_draft_owner VALUES (:h, :d, 1, :b)").param("h", hearing).param("d", DAY)
                .param("b", batch).update();
        client.sql("INSERT INTO bulk_draft_owner VALUES (:h, :d, 3, :b)").param("h", other).param("d", DAY)
                .param("b", OTHER_BULK).update();
        refused(client, "INSERT INTO bulk_draft_owner VALUES ('" + hearing + "', '" + DAY + "', 2, '" + batch + "')");
        refused(client, "INSERT INTO bulk_draft_owner VALUES ('" + hearing + "', '" + DAY.plusDays(1) + "', 0, '"
                + batch + "')");
        assertThat(new JdbcBulkDraftVersions(client).versionsWritten(List.of(hearing, other), DAY))
                .as("the ownership read, a batch row no longer needed").containsExactlyInAnyOrderEntriesOf(
                        Map.of(hearing, 1, other, 3));
        assertThat(new JdbcBulkDraftVersions(client).versionsWritten(List.of(hearing), DAY.plusDays(1))).isEmpty();

        // The row's claim, deadline and slot checks, and one row per slot.
        final String row = " WHERE bulk_id = '" + batch + "' AND hearing_id = '" + hearing + "'";
        refused(client, "UPDATE bulk_resulting_hearing SET claim_owner = 'worker'" + row);
        refused(client, "UPDATE bulk_resulting_hearing SET claim_owner = 'worker', claim_token = gen_random_uuid(), "
                + "claim_expires_at = now() + interval '2 minutes'" + row);
        refused(client, "UPDATE bulk_resulting_hearing SET claim_owner = 'worker', claim_token = gen_random_uuid(), "
                + "claim_expires_at = now() + interval '2 minutes', claim_deadline_at = now() + interval '3 minutes'"
                + row);
        refused(client, "UPDATE bulk_resulting_hearing SET status = 'SUCCESS', inflight_slot = 1" + row);
        client.sql("UPDATE bulk_resulting_hearing SET status = 'IN_PROGRESS', claim_owner = 'worker', "
                + "claim_token = gen_random_uuid(), claim_expires_at = now() + interval '2 minutes', "
                + "claim_deadline_at = now() + interval '90 seconds', inflight_slot = 1" + row).update();
        refused(client, "UPDATE bulk_resulting_hearing SET inflight_slot = 1 WHERE bulk_id = '" + batch
                + "' AND hearing_id = '" + other + "'");

        // The slot's taken check and its link to the row.
        refused(client, "UPDATE bulk_inflight SET bulk_id = '" + batch + "' WHERE token_id = 1");
        refused(client, "UPDATE bulk_inflight SET bulk_id = '" + OTHER_BULK + "', hearing_id = '" + hearing
                + "', taken_at = now() WHERE token_id = 1");
        client.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = 1")
                .param("b", batch).param("h", hearing).update();
        refused(client, "UPDATE bulk_inflight SET bulk_id = '" + batch + "', hearing_id = '" + hearing
                + "', taken_at = now() WHERE token_id = 2");
    }

    // ---------------------------------------------------------------- 003's statements on V3

    @Test
    @DisplayName("003's take, replay and the search's snapshot run unchanged on V3 beside 004's claimed rows")
    void the_003_releases_statements_should_run_unchanged_on_v3_with_004s_rows_present() {
        final String schema = "at_v3";
        flyway(schema, "3").migrate();
        final DataSource dataSource = dataSource(schema);
        final JdbcClient client = JdbcClient.create(dataSource);
        assertThat(applied(client)).as("V3, not later").containsExactly("1:true", "2:true", "3:true");
        final JdbcBatchStore store = store(dataSource);
        final UUID first = UUID.fromString("a0000000-0000-4000-8000-000000000001");
        final UUID second = UUID.fromString("a0000000-0000-4000-8000-000000000002");
        final UUID third = UUID.fromString("a0000000-0000-4000-8000-000000000003");
        final UUID batchA = UUID.fromString("b0000000-0000-4000-8000-00000000000a");
        final UUID batchB = UUID.fromString("b0000000-0000-4000-8000-00000000000b");
        final UUID batchC = UUID.fromString("b0000000-0000-4000-8000-00000000000c");

        assertThat(store.take(newBatch(batchA, List.of(first, second)))).as("003's take on V3")
                .contains(new SubmitResult.Accepted(batchA, 2, List.of()));
        assertThat(row(client, batchA, first)).containsEntry(STATUS, "PENDING").containsEntry("attempts", 0)
                .containsEntry("share_ids", 0).containsEntry("confirmed", 0).containsEntry("unclaimed", true)
                .containsEntry("inflight_slot", null).containsEntry("due", true);
        // 004 claims the first hearing: the claim columns, a slot taken and a step sent.
        client.sql("""
                        UPDATE bulk_resulting_hearing
                           SET status = 'IN_PROGRESS', step = 'SHARE_SENT', attempt = 1, claim_owner = 'worker-v3',
                               claim_token = gen_random_uuid(), claim_expires_at = now() + interval '3 seconds',
                               claim_deadline_at = now() + interval '2 seconds', inflight_slot = 1,
                               command_correlation_id = 'synthetic-share', share_correlation_ids = ARRAY['synthetic-share'],
                               read_targets = CAST('[]' AS jsonb), version_read = 0, step_started_at = now()
                         WHERE bulk_id = :b AND hearing_id = :h""")
                .param("b", batchA).param("h", first).update();
        client.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = 1")
                .param("b", batchA).param("h", first).update();
        client.sql("UPDATE bulk_resulting_hearing SET status = 'VALIDATION_FAILED', step = 'SHARE_SENT', "
                + "failure_code = 'RESULTS_VALIDATION_FAILED' WHERE bulk_id = :b AND hearing_id = :h")
                .param("b", batchA).param("h", second).update();

        assertThat(store.take(newBatch(batchB, List.of(first, second, third)))).as("the held hearing not taken")
                .contains(new SubmitResult.Accepted(batchB, 2, List.of(first)));
        assertThat(row(client, batchB, first)).containsEntry(STATUS, "NOT_TAKEN")
                .containsEntry("taken_by_bulk_id", batchA).containsEntry("due", false);
        assertThat(store.take(newBatch(batchC, List.of(first)))).as("nothing taken: REFUSED")
                .contains(new SubmitResult.NoneTaken(batchC, List.of(first)));
        assertThat(store.take(newBatch(batchA, List.of(first)))).as("a bulkId already committed").isEmpty();
        final Optional<RecordedBatch> replayed = store.find(batchC);
        assertThat(replayed).hasValueSatisfying(recorded -> assertThat(recorded.answer())
                .isEqualTo(new SubmitResult.NoneTaken(batchC, List.of(first))));
        assertThat(store.find(batchB)).hasValueSatisfying(recorded -> assertThat(recorded.answer())
                .isEqualTo(new SubmitResult.Accepted(batchB, 2, List.of(first))));
        assertThat(client.sql("SELECT status FROM bulk_resulting WHERE bulk_id = :b").param("b", batchC)
                .query(String.class).single()).isEqualTo("REFUSED");

        final BatchSnapshot snapshot = new BatchStateRepository(client,
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)), new JdbcBulkDraftVersions(client))
                .snapshot(Set.of(first, second, third), DAY, USER);
        assertThat(snapshot.inFlight()).as("the search's reads on V3").containsExactlyInAnyOrder(first, second, third);
        assertThat(snapshot.labelled()).isEmpty();
        assertThat(snapshot.inFlightCount()).isEqualTo(3);
    }
}

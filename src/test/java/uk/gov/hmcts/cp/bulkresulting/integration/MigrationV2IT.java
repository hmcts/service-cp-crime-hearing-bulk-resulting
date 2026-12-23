package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 003's V2 (data-model.md; constitution Principle VIII; plan rows FR-034 and No RESERVING): applied over
 * V1 with a batch in each V1 batch status and a row in each V1 row status, every V1 row and column is
 * kept; {@code hearing_date} is filled and equal to {@code hearing_day}, and a write that makes them
 * differ is refused; REFUSED is admitted as a batch status; no other check is widened; V2 adds no
 * RESERVING value and no {@code reserve_until} column, and REFUSED is no row status. V1 and V2 are
 * applied by Flyway to a schema of their own. Every fixture is synthetic.
 */
@Testcontainers
@DisplayName("V2 over V1 (FR-034, No RESERVING)")
class MigrationV2IT {

    private static final String SCHEMA = "upgrade_v1_v2";
    private static final Pattern QUOTED = Pattern.compile("'([^']+)'");
    private static final List<String> V1_BATCH_STATUSES = List.of("IN_PROGRESS", "COMPLETED", "PARTIAL", "FAILED");
    private static final List<String> V1_ROW_STATUSES = List.of("PENDING", "IN_PROGRESS", "UNCONFIRMED", "SUCCESS",
            "SHARED_ELSEWHERE", "NOT_ELIGIBLE", "DRAFT_IN_PROGRESS", "CONFLICT", "SLOTS_UNAVAILABLE",
            "TECHNICAL_FAILURE", "NOT_SHARED", "NOT_TAKEN");
    private static final String BATCH_STATUS_CHECK = "bulk_resulting_status_check";
    private static final String V2_COLUMNS_OF_THE_BATCH = " - 'hearing_date' - 'template_validation_mode' - 'batch_ref'";
    private static final UUID USER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111111");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static JdbcClient jdbc;
    private static Map<String, String> v1Constraints;
    private static List<String> v1Batches;
    private static List<String> v1Rows;
    private static List<String> v1Tokens;

    @BeforeAll
    static void upgradeV1RowsToV2() {
        jdbc = JdbcClient.create(new DriverManagerDataSource(POSTGRES.getJdbcUrl()
                + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA,
                POSTGRES.getUsername(), POSTGRES.getPassword()));
        flyway("1").migrate();
        seedV1();
        v1Constraints = constraints();
        v1Batches = rows("bulk_resulting", "");
        v1Rows = rows("bulk_resulting_hearing", "");
        v1Tokens = rows("bulk_inflight", "");
        flyway("2").migrate();
    }

    private static Flyway flyway(final String target) {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(SCHEMA).locations("classpath:db/migration").target(target).load();
    }

    /** A batch in each V1 batch status, each on its own day, and a row in each V1 row status. */
    private static void seedV1() {
        int day = 1;
        int hearing = 1;
        for (final String status : V1_BATCH_STATUSES) {
            final UUID bulkId = UUID.fromString("b4000000-0000-4000-8000-%012d".formatted(day));
            jdbc.sql("""
                            INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                        template, attendance_type, status, hearing_count)
                            VALUES (:b, :u, 'hash', :court, :day, '[{"shortCode": "WDN"}]', 'IN_PERSON', :s, 3)""")
                    .param("b", bulkId).param("u", USER).param("court", COURT)
                    .param("day", LocalDate.of(2026, 11, day)).param("s", status).update();
            day++;
        }
        final UUID first = UUID.fromString("b4000000-0000-4000-8000-000000000001");
        for (final String status : V1_ROW_STATUSES) {
            jdbc.sql("""
                            INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, case_ids, status, taken_by_bulk_id)
                            VALUES (:b, :h, ARRAY[:c]::uuid[], :s, :t)""")
                    .param("b", first).param("h", UUID.fromString("aaaaaaaa-0000-4000-8000-%012d".formatted(hearing)))
                    .param("c", UUID.fromString("cccccccc-0000-4000-8000-%012d".formatted(hearing))).param("s", status)
                    .param("t", "NOT_TAKEN".equals(status)
                            ? UUID.fromString("b4000000-0000-4000-8000-000000000002") : null)
                    .update();
            hearing++;
        }
    }

    private static List<String> rows(final String table, final String without) {
        return jdbc.sql("SELECT (to_jsonb(t)" + without + ")::text FROM " + table + " t ORDER BY 1")
                .query(String.class).list();
    }

    /** Every constraint in the schema, by name, with its definition. */
    private static Map<String, String> constraints() {
        final Map<String, String> found = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT c.conname, pg_get_constraintdef(c.oid) FROM pg_constraint c
                        JOIN pg_namespace n ON n.oid = c.connamespace
                        WHERE n.nspname = :schema ORDER BY c.conname""")
                .param("schema", SCHEMA)
                .query((rs, rowNum) -> found.put(rs.getString(1), rs.getString(2)))
                .list();
        return found;
    }

    private static Set<String> values(final String definition) {
        final Matcher matcher = QUOTED.matcher(definition);
        final Set<String> found = new LinkedHashSet<>();
        matcher.results().forEach(result -> found.add(result.group(1)));
        return found;
    }

    private static void insertBatch(final UUID bulkId, final String status, final String mode) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, template_validation_mode, status)
                        VALUES (:b, :u, 'hash', :court, DATE '2026-12-01', DATE '2026-12-01', '[]', :m, :s)""")
                .param("b", bulkId).param("u", USER).param("court", COURT).param("m", mode).param("s", status)
                .update();
    }

    @Test
    @DisplayName("V1 and V2 are applied, in order, successfully")
    void v1_and_v2_should_be_applied() {
        assertThat(jdbc.sql("""
                        SELECT version || ':' || success FROM flyway_schema_history
                        WHERE version IS NOT NULL ORDER BY installed_rank""").query(String.class).list())
                .containsExactly("1:true", "2:true");
    }

    @Test
    @DisplayName("Every V1 row and column is kept; V2's columns are filled or empty as data-model.md says")
    void every_v1_row_should_be_kept() {
        assertThat(rows("bulk_resulting", V2_COLUMNS_OF_THE_BATCH)).isEqualTo(v1Batches).hasSize(4);
        assertThat(rows("bulk_resulting_hearing", " - 'next_attempt_at'")).isEqualTo(v1Rows).hasSize(12);
        assertThat(rows("bulk_inflight", "")).isEqualTo(v1Tokens);
        assertThat(jdbc.sql("SELECT DISTINCT status FROM bulk_resulting").query(String.class).list())
                .containsExactlyInAnyOrderElementsOf(V1_BATCH_STATUSES);
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_resulting WHERE template_validation_mode = 'enforce'"
                + " AND batch_ref IS NULL").query(Integer.class).single()).isEqualTo(4);
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_resulting_hearing WHERE next_attempt_at IS NULL")
                .query(Integer.class).single()).isEqualTo(12);
    }

    @Test
    @DisplayName("hearing_date is filled equal to hearing_day, and a write that makes them differ is refused")
    void hearing_date_should_equal_hearing_day_and_never_differ() {
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_resulting WHERE hearing_date = hearing_day")
                .query(Integer.class).single()).isEqualTo(4);
        assertThatThrownBy(() -> jdbc.sql("UPDATE bulk_resulting SET hearing_date = hearing_date + 1").update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE bulk_resulting SET hearing_date = NULL").update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("REFUSED is admitted as a batch status; the mode is checked")
    void refused_should_be_admitted_and_the_mode_checked() {
        final UUID refused = UUID.fromString("b4000000-0000-4000-8000-0000000000aa");
        insertBatch(refused, "REFUSED", "log-only");

        assertThat(jdbc.sql("SELECT status FROM bulk_resulting WHERE bulk_id = :b").param("b", refused)
                .query(String.class).single()).isEqualTo("REFUSED");
        assertThatThrownBy(() -> insertBatch(UUID.fromString("b4000000-0000-4000-8000-0000000000ab"), "IN_PROGRESS",
                "warn")).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.sql("DELETE FROM bulk_resulting WHERE bulk_id = :b").param("b", refused).update();
    }

    @Test
    @DisplayName("No other check is widened: only the batch status gains REFUSED; V2 adds the date and mode checks")
    void no_other_check_should_be_widened() {
        final Map<String, String> v2Constraints = constraints();

        assertThat(v2Constraints.keySet()).containsAll(v1Constraints.keySet());
        v1Constraints.forEach((name, definition) -> {
            if (BATCH_STATUS_CHECK.equals(name)) {
                final Set<String> widened = new LinkedHashSet<>(values(definition));
                widened.add("REFUSED");
                assertThat(values(v2Constraints.get(name))).as(name).containsExactlyInAnyOrderElementsOf(widened);
            } else {
                assertThat(v2Constraints.get(name)).as(name).isEqualTo(definition);
            }
        });
        final Set<String> added = new LinkedHashSet<>(v2Constraints.keySet());
        added.removeAll(v1Constraints.keySet());
        assertThat(added).containsExactlyInAnyOrder("bulk_resulting_hearing_date_check",
                "bulk_resulting_template_validation_mode_check");
    }

    @Test
    @DisplayName("No RESERVING: no RESERVING value, no reserve_until column, and REFUSED is no row status")
    void v2_should_add_no_reserving_value_no_reserve_until_and_no_refused_row() {
        assertThat(constraints().values()).noneMatch(definition -> definition.contains("RESERVING"));
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM information_schema.columns
                        WHERE table_schema = :schema AND column_name = 'reserve_until'""")
                .param("schema", SCHEMA).query(Integer.class).single()).isZero();
        final UUID first = UUID.fromString("b4000000-0000-4000-8000-000000000001");
        for (final String status : List.of("REFUSED", "RESERVING")) {
            assertThatThrownBy(() -> jdbc.sql("""
                            INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status)
                            VALUES (:b, :h, :s)""")
                    .param("b", first).param("h", UUID.randomUUID()).param("s", status).update())
                    .as(status).isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThatThrownBy(() -> insertBatch(UUID.fromString("b4000000-0000-4000-8000-0000000000ac"), "RESERVING",
                "enforce")).isInstanceOf(DataIntegrityViolationException.class);
    }
}

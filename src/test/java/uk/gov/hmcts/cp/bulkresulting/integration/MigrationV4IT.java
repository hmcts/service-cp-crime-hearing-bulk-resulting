package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.USER;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEventState;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeEventName;
import uk.gov.hmcts.cp.bulkresulting.events.jms.EnvelopeReader;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId.CommandStep;
import uk.gov.hmcts.cp.bulkresulting.support.DirectIntake;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 005's V4 (data-model.md; constitution Principle VIII): applied over V3 with rows present, every V3
 * row and column kept and the new columns empty; V1 to V4 applied from empty, then a VALIDATION_FAILED
 * outcome and a confirmed save's ownership record written through the service's own intake; the
 * previous release's queries (the search's reads as released before V2 to V4, at {@code 07ae875}) run
 * unchanged against V4 with 005's rows in place; the inbox's CHECK value sets against the Java enums.
 * The service's context migrates {@code public} from empty; the upgrade runs in a schema of its own on
 * the same server. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.events.enabled=true", "spring.artemis.mode=embedded",
    "bulkresulting.events.sweep-interval=1h", "bulkresulting.pipeline.poll-interval=1h"})
class MigrationV4IT {

    private static final String UPGRADE = "upgrade_v3_v4";
    private static final Pattern QUOTED = Pattern.compile("'([^']+)'");
    private static final UUID OTHER_BULK = UUID.fromString("b0000000-0000-4000-8000-000000000009");
    private static final LocalDate DAY = LocalDate.parse(PipelineRows.DAY);
    private static final String STATUS = "status";
    /** The tables V1 to V3 created, each read back whole. */
    private static final List<String> V3_TABLES = List.of("bulk_resulting", "bulk_resulting_hearing",
            "bulk_inflight", "bulk_draft_owner");
    /** The row statuses 005 writes (data-model, hearing row). */
    private static final List<String> WRITTEN_BY_005 = List.of("IN_PROGRESS", "UNCONFIRMED", "SUCCESS",
            "SHARED_ELSEWHERE", "NOT_ELIGIBLE", "TECHNICAL_FAILURE", "VALIDATION_FAILED");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private ApplicationContext context;

    @BeforeEach
    void reset() {
        PipelineRows.clear(jdbc);
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
        PipelineRows.batch(jdbc, "NOT_PRESENT");
    }

    // ---------------------------------------------------------------- helpers

    private static Flyway flyway(final String schema, final String target) {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).locations("classpath:db/migration").target(target).load();
    }

    private static JdbcClient in(final String schema) {
        return JdbcClient.create(new DriverManagerDataSource(POSTGRES.getJdbcUrl()
                + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword()));
    }

    private static List<String> rows(final JdbcClient client, final String table) {
        return client.sql("SELECT to_jsonb(t)::text FROM " + table + " t ORDER BY to_jsonb(t)::text")
                .query(String.class).list();
    }

    private static List<String> rowsWithoutV4Columns(final JdbcClient client, final String table) {
        return client.sql("SELECT (to_jsonb(t) - 'first_unconfirmed_at' - 'last_unconfirmed_at')::text FROM "
                + table + " t ORDER BY 1").query(String.class).list();
    }

    private static List<String> values(final JdbcClient client, final String constraint) {
        final String definition = client.sql("""
                        SELECT pg_get_constraintdef(c.oid) FROM pg_constraint c
                        JOIN pg_namespace n ON n.oid = c.connamespace
                        WHERE c.conname = :c AND n.nspname = current_schema()""")
                .param("c", constraint).query(String.class).single();
        final Matcher matcher = QUOTED.matcher(definition);
        return matcher.results().map(result -> result.group(1)).toList();
    }

    private static List<String> applied(final JdbcClient client) {
        return client.sql("""
                        SELECT version || ':' || success FROM flyway_schema_history
                        WHERE version IS NOT NULL ORDER BY installed_rank""").query(String.class).list();
    }

    private static void assertChecksMatchTheEnums(final JdbcClient client) {
        assertThat(values(client, "bulk_event_inbox_name_check")).containsExactlyInAnyOrderElementsOf(
                Arrays.stream(OutcomeEventName.values()).map(OutcomeEventName::wireName).toList());
        assertThat(values(client, "bulk_event_inbox_step_check")).containsExactlyInAnyOrderElementsOf(
                Arrays.stream(CommandStep.values()).map(CommandStep::token).toList());
        assertThat(values(client, "bulk_event_inbox_state_check")).containsExactlyInAnyOrderElementsOf(
                Arrays.stream(KeptEventState.values()).map(KeptEventState::name).toList());
        assertThat(values(client, "bulk_resulting_hearing_status_check")).containsAll(WRITTEN_BY_005);
    }

    /** Takes an event as the subscription would: through the service's intake, applied on this thread. */
    private boolean deliver(final String name, final String correlation, final String payload) {
        return DirectIntake.of(context).accept(EnvelopeReader.read("""
                {"_metadata": {"id": "%s", "name": "%s", "correlation": {"client": "%s"}}, %s}"""
                .formatted(UUID.randomUUID(), name, correlation, payload)));
    }

    private void waitingOnShare(final UUID hearing, final int slot) {
        PipelineRows.row(jdbc, hearing, "IN_PROGRESS", "SHARE_SENT", "command_correlation_id = '"
                + PipelineRows.shareId(hearing) + "', share_correlation_ids = ARRAY['" + PipelineRows.shareId(hearing)
                + "'], next_attempt_at = now() + interval '1 minute'");
        jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = :s")
                .param("b", BULK).param("h", hearing).param("s", slot).update();
        jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = :s WHERE hearing_id = :h").param("s", slot)
                .param("h", hearing).update();
    }

    private Map<String, Object> row(final UUID hearing) {
        return jdbc.sql("""
                        SELECT status, step, failure_code, inflight_slot, first_unconfirmed_at IS NOT NULL AS first,
                               last_unconfirmed_at IS NOT NULL AS last
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    // ---------------------------------------------------------------- V4 over V3

    @Test
    @DisplayName("V4 over V3 with rows present: every row and column kept, the new columns empty")
    void v4_over_v3_with_rows_present_should_keep_every_row_and_add_only_empty_columns() {
        flyway(UPGRADE, "3").migrate();
        final JdbcClient upgrade = in(UPGRADE);
        assertThat(applied(upgrade)).containsExactly("1:true", "2:true", "3:true");
        final UUID inFlight = UUID.randomUUID();
        final UUID shared = UUID.randomUUID();
        final UUID failed = UUID.randomUUID();
        final UUID notTaken = UUID.randomUUID();
        upgrade.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode, batch_ref)
                        VALUES (:b, :u, 'hash', '11111111-1111-4111-8111-111111111111', :d, :d, CAST(:t AS jsonb),
                                'NOT_PRESENT', CAST(:c AS jsonb), 'IN_PROGRESS', 4, 'enforce', gen_random_uuid())""")
                .param("b", BULK).param("u", USER).param("d", DAY).param("t", PipelineRows.TEMPLATE)
                .param("c", PipelineRows.CLERK).update();
        upgrade.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, read_targets,
                                                            version_read, next_attempt_at, command_correlation_id,
                                                            share_correlation_ids, confirmed_defendant_ids,
                                                            claim_owner, claim_token, claim_expires_at,
                                                            claim_deadline_at, attempts, step_started_at,
                                                            row_version)
                        VALUES (:b, :h, 'IN_PROGRESS', 'SHARE_SENT', 1, CAST(:t AS jsonb), 3, now(), :id,
                                ARRAY[:id], ARRAY[CAST(:d1 AS uuid)], 'worker-1', gen_random_uuid(),
                                now() + interval '2 minutes', now() + interval '90 seconds', 1, now(), 7)""")
                .param("b", BULK).param("h", inFlight).param("t", PipelineRows.TARGETS)
                .param("id", PipelineRows.shareId(inFlight)).param("d1", PipelineRows.D1.toString()).update();
        upgrade.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = 3")
                .param("b", BULK).param("h", inFlight).update();
        upgrade.sql("UPDATE bulk_resulting_hearing SET inflight_slot = 3 WHERE hearing_id = :h").param("h", inFlight)
                .update();
        upgrade.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, failure_code,
                                                            failure_detail, shared_by, shared_at, taken_by_bulk_id)
                        VALUES (:b, :shared, 'SUCCESS', 'SHARE_SENT', 1, NULL, NULL, NULL, NULL, NULL),
                               (:b, :failed, 'VALIDATION_FAILED', 'SHARE_SENT', 1, 'RESULTS_VALIDATION_FAILED',
                                'step=share;attempt=1;event=results-validation-failed', NULL, NULL, NULL),
                               (:b, :notTaken, 'NOT_TAKEN', NULL, 0, NULL, NULL, NULL, NULL, :other)""")
                .param("b", BULK).param("shared", shared).param("failed", failed).param("notTaken", notTaken)
                .param("other", OTHER_BULK).update();
        upgrade.sql("INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id) "
                + "VALUES (:h, :d, 4, :b)").param("h", shared).param("d", DAY).param("b", BULK).update();
        final Map<String, List<String>> before = V3_TABLES.stream()
                .collect(Collectors.toMap(table -> table, table -> rows(upgrade, table)));

        // V4 named, not the latest: V5 (006) follows it.
        flyway(UPGRADE, "4").migrate();

        assertThat(applied(upgrade)).containsExactly("1:true", "2:true", "3:true", "4:true");
        for (final String table : V3_TABLES) {
            assertThat(rowsWithoutV4Columns(upgrade, table)).as(table + " unchanged").isEqualTo(before.get(table));
        }
        assertThat(upgrade.sql("""
                        SELECT count(*) FROM bulk_resulting_hearing
                        WHERE first_unconfirmed_at IS NOT NULL OR last_unconfirmed_at IS NOT NULL""")
                .query(Integer.class).single()).as("the new columns empty").isZero();
        assertThat(upgrade.sql("SELECT count(*) FROM bulk_event_inbox").query(Integer.class).single()).isZero();
        assertChecksMatchTheEnums(upgrade);
        upgrade.sql("""
                        INSERT INTO bulk_event_inbox (event_id, event_name, correlation_id, bulk_id, hearing_id,
                                                      hearing_day, attempt, step)
                        VALUES (gen_random_uuid(), 'public.events.hearing.hearing-resulted-success', :id, :b, :h, :d,
                                1, 'share')""")
                .param("id", PipelineRows.shareId(inFlight)).param("b", BULK).param("h", inFlight).param("d", DAY)
                .update();
        assertThat(upgrade.sql("SELECT state || ':' || failure_count || ':' || (next_apply_at <= now()) "
                + "FROM bulk_event_inbox").query(String.class).single()).as("a receipt's defaults")
                .isEqualTo("RECEIVED:0:true");
    }

    // ---------------------------------------------------------------- V1 to V4 from empty

    @Test
    @DisplayName("V1 to V4 from empty, then a VALIDATION_FAILED outcome and a confirmed save's ownership record")
    void v1_to_v4_from_empty_should_take_a_validation_failed_outcome_and_an_ownership_write() {
        // The context migrates to the latest version, V5 (006), which adds nothing these statements touch.
        assertThat(applied(jdbc)).as("the context migrated public from empty")
                .containsExactly("1:true", "2:true", "3:true", "4:true", "5:true");
        assertChecksMatchTheEnums(jdbc);
        final UUID validated = UUID.randomUUID();
        final UUID saved = UUID.randomUUID();
        waitingOnShare(validated, 4);
        PipelineRows.row(jdbc, saved, "IN_PROGRESS", "DRAFT_SENT", "command_correlation_id = '"
                + PipelineRows.saveId(saved) + "', version_read = 2, next_attempt_at = now() + interval '1 minute'");

        assertThat(deliver("public.hearing.results-validation-failed", PipelineRows.shareId(validated),
                "\"hearingId\": \"%s\", \"hearingDay\": \"%s\", \"rulesEvaluated\": [\"R1\"]"
                        .formatted(validated, DAY))).isTrue();
        assertThat(deliver("public.hearing.draft-result-saved", PipelineRows.saveId(saved),
                "\"hearingId\": \"%s\"".formatted(saved))).isTrue();

        assertThat(row(validated)).containsEntry(STATUS, "VALIDATION_FAILED")
                .containsEntry("failure_code", "RESULTS_VALIDATION_FAILED").containsEntry("inflight_slot", null);
        assertThat(row(saved)).containsEntry(STATUS, "IN_PROGRESS").containsEntry("step", "DRAFT_SAVED");
        assertThat(jdbc.sql("SELECT hearing_day || ':' || version_written || ':' || bulk_id FROM bulk_draft_owner "
                + "WHERE hearing_id = :h").param("h", saved).query(String.class).single())
                .isEqualTo(DAY + ":3:" + BULK);
        assertThat(jdbc.sql("SELECT string_agg(state || ':' || reason, ',' ORDER BY state) FROM bulk_event_inbox")
                .query(String.class).single()).isEqualTo("APPLIED:CHANGED,APPLIED:CHANGED");
        assertThat(jdbc.sql("SELECT array_to_string(rules_evaluated, ',') FROM bulk_event_inbox "
                + "WHERE hearing_id = :h").param("h", validated).query(String.class).single()).isEqualTo("R1");
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                .single()).isZero();
    }

    // ---------------------------------------------------------------- the previous release's queries

    @Test
    @DisplayName("The previous release's queries (the search's reads at 07ae875) answer as before against V4")
    void the_previous_releases_queries_should_run_against_v4_with_005s_rows_in_place() {
        final UUID parked = UUID.randomUUID();
        final UUID shared = UUID.randomUUID();
        final UUID validated = UUID.randomUUID();
        waitingOnShare(parked, 1);
        waitingOnShare(shared, 2);
        waitingOnShare(validated, 3);
        deliver("public.hearing.manage-results-failed", PipelineRows.shareId(parked), """
                "hearingId": "%s", "error": {"type": "VERSION", "code": "102"}, "info": {"hearingDay": "%s"}"""
                .formatted(parked, DAY));
        deliver("public.events.hearing.hearing-resulted-success", PipelineRows.shareId(shared),
                "\"hearingId\": \"%s\"".formatted(shared));
        deliver("public.hearing.results-validation-failed", PipelineRows.shareId(validated),
                "\"hearingId\": \"%s\"".formatted(validated));
        assertThat(row(parked)).containsEntry(STATUS, "UNCONFIRMED").containsEntry("failure_code", "CONFLICT_PENDING")
                .containsEntry("first", true).containsEntry("last", true);
        assertThat(row(shared)).containsEntry(STATUS, "SUCCESS");
        assertThat(row(validated)).containsEntry(STATUS, "VALIDATION_FAILED");
        final List<UUID> hearings = List.of(parked, shared, validated);
        final List<String> inFlight = List.of("PENDING", "IN_PROGRESS", "UNCONFIRMED");

        // As BatchStateRepository ran them at 07ae875, with that release's LabelStatuses.
        assertThat(jdbc.sql("""
                        SELECT DISTINCT hearing_id FROM bulk_resulting_hearing
                        WHERE hearing_id IN (:hearingIds) AND status IN (:statuses)
                        """).param("hearingIds", hearings).param("statuses", inFlight).query(UUID.class).list())
                .as("in flight").containsExactly(parked);
        assertThat(jdbc.sql("""
                        SELECT DISTINCT h.hearing_id
                        FROM bulk_resulting_hearing h
                        JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                        WHERE h.hearing_id IN (:hearingIds) AND b.hearing_day = :hearingDate
                          AND h.status IN (:statuses)
                        """).param("hearingIds", hearings).param("hearingDate", DAY)
                .param("statuses", List.of("SUCCESS", "SHARED_ELSEWHERE")).query(UUID.class).list())
                .as("shared by bulk").containsExactly(shared);
        assertThat(jdbc.sql("""
                        SELECT latest.hearing_id FROM (
                            SELECT DISTINCT ON (h.hearing_id) h.hearing_id, h.status
                            FROM bulk_resulting_hearing h
                            JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                            WHERE h.hearing_id IN (:hearingIds) AND h.status <> :ignored
                            ORDER BY h.hearing_id, b.created_at DESC, b.bulk_id DESC
                        ) latest
                        WHERE latest.status IN (:statuses)
                        """).param("hearingIds", hearings).param("ignored", "NOT_TAKEN")
                .param("statuses", List.of("DRAFT_IN_PROGRESS", "CONFLICT", "VALIDATION_FAILED", "TECHNICAL_FAILURE",
                        "NOT_SHARED")).query(UUID.class).list())
                .as("failed to share").containsExactly(validated);
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM bulk_resulting_hearing h
                        JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                        WHERE b.created_by = :userId AND h.status IN (:statuses)
                        """).param("userId", USER).param("statuses", inFlight).query(Integer.class).single())
                .as("the submitter's in-flight count").isEqualTo(1);
    }
}

package uk.gov.hmcts.cp.bulkresulting.support;

import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Seeds and reads synthetic batch and hearing rows for the pipeline and event suites. */
public final class PipelineRows {

    /** The submitter. */
    public static final UUID USER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    /** A batch. */
    public static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000001");
    /** First defendant. */
    public static final UUID D1 = UUID.fromString("d0000000-0000-4000-8000-000000000001");
    /** Second defendant. */
    public static final UUID D2 = UUID.fromString("d0000000-0000-4000-8000-000000000002");
    /** The hearing day. */
    public static final String DAY = "2026-12-01";
    /** D1 under the first case; D2 and D1 again under the second. */
    public static final String TARGETS = """
            [{"caseId": "c0000000-0000-4000-8000-000000000001",
              "defendants": [{"defendantId": "%1$s", "offenceIds": ["f0000000-0000-4000-8000-000000000001"]}]},
             {"caseId": "c0000000-0000-4000-8000-000000000002",
              "defendants": [{"defendantId": "%2$s", "masterDefendantId": "%2$s", "offenceIds": []},
                             {"defendantId": "%1$s", "offenceIds": []}]}]""".formatted(D1, D2);

    /** A synthetic stored template of one line, in 003's stored form. */
    public static final String TEMPLATE = """
            [{"lineId": "10000000-0000-4000-8000-000000000001", "childLineIds": [],
              "resultDefinitionId": "20000000-0000-4000-8000-000000000001", "shortCode": "WDN",
              "resultLabel": "Synthetic withdrawn", "level": "OFFENCE", "category": "F", "prompts": []}]""";
    /** Reference data's notepad parse, under {@code CP_BASE_URL}. */
    public static final String DEFINITIONS_PATH =
            "/referencedata-query-api/query/api/rest/referencedata/definition";
    /** The notepad parse's media type. */
    public static final String DEFINITIONS_TYPE = "application/vnd.referencedata.notepad.parse-result-definition+json";
    /** Reference data's synthetic notepad answer for the template's one short code, on the hearing date. */
    public static final String DEFINITIONS = """
            {"originalText": "WDN", "resultDefinitionId": "20000000-0000-4000-8000-000000000001",
             "shortCode": "wdn", "resultDefinitionGroup": "Synthetic group", "promptChoices": [],
             "childResultDefinitions": []}""";
    /** A synthetic clerk profile, as 003 stores it. */
    public static final String CLERK = """
            {"userId": "77777777-7777-4777-8777-777777777777", "firstName": "Synthetic", "lastName": "Clerk"}""";

    private PipelineRows() {
    }

    /**
     * Empties the batch tables and frees every slot.
     *
     * @param jdbc the JDBC client
     */
    public static void clear(final JdbcClient jdbc) {
        jdbc.sql("UPDATE bulk_inflight SET bulk_id = NULL, hearing_id = NULL, taken_at = NULL").update();
        jdbc.sql("DELETE FROM bulk_event_inbox").update();
        jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = NULL").update();
        jdbc.sql("DELETE FROM bulk_resulting_hearing").update();
        jdbc.sql("DELETE FROM bulk_resulting").update();
    }

    /**
     * Seeds a batch with a one-line template and a clerk profile, both synthetic.
     *
     * @param jdbc       the JDBC client
     * @param attendance the batch's attendance
     */
    public static void batch(final JdbcClient jdbc, final String attendance) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode)
                        VALUES (:b, :u, 'hash', '11111111-1111-4111-8111-111111111111', DATE '2026-12-01',
                                DATE '2026-12-01', CAST(:t AS jsonb), :a, CAST(:c AS jsonb), 'IN_PROGRESS', 1,
                                'enforce')""")
                .param("b", BULK).param("u", USER).param("a", attendance).param("t", TEMPLATE).param("c", CLERK)
                .update();
    }

    /**
     * Seeds a due row; a row with a step has been read, with no draft (L = 0).
     *
     * @param jdbc      the JDBC client
     * @param hearingId the hearing
     * @param status    the status
     * @param step      the step
     * @param extra     further SQL assignments, or empty
     */
    public static void row(final JdbcClient jdbc, final UUID hearingId, final String status, final String step,
                           final String extra) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, read_targets,
                                                            version_read, next_attempt_at)
                        VALUES (:b, :h, :s, :step, 1, CAST(:t AS jsonb),
                                CASE WHEN CAST(:step AS text) IS NULL THEN NULL ELSE 0 END,
                                now() - interval '1 second')""")
                .param("b", BULK).param("h", hearingId).param("s", status).param("step", step).param("t", TARGETS)
                .update();
        if (!extra.isEmpty()) {
            jdbc.sql("UPDATE bulk_resulting_hearing SET " + extra + " WHERE hearing_id = :h").param("h", hearingId)
                    .update();
        }
    }

    /**
     * Reads a row.
     *
     * @param jdbc      the JDBC client
     * @param hearingId the hearing
     * @return its columns
     */
    public static Map<String, Object> read(final JdbcClient jdbc, final UUID hearingId) {
        return jdbc.sql("""
                        SELECT status, step, failure_code, failure_detail, pending_defendant_id::text AS pending,
                               array_to_string(confirmed_defendant_ids, ',') AS confirmed, command_correlation_id,
                               row_version, claim_token IS NULL AS unclaimed, inflight_slot, attempts,
                               step_started_at IS NOT NULL AS started, next_attempt_at <= now() AS due,
                               next_attempt_at IS NULL AS not_due,
                               array_to_string(share_correlation_ids, ',') AS share_ids
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearingId).query().singleRow();
    }

    /**
     * Records an attendance as confirmed, as 005 does (004's row contract).
     *
     * @param jdbc      the JDBC client
     * @param hearingId the hearing
     * @param defendant the defendant
     */
    public static void confirm(final JdbcClient jdbc, final UUID hearingId, final UUID defendant) {
        jdbc.sql("""
                        UPDATE bulk_resulting_hearing
                           SET confirmed_defendant_ids = array_append(confirmed_defendant_ids, :d),
                               pending_defendant_id = NULL, attempts = 0, step_started_at = NULL,
                               next_attempt_at = now() - interval '1 second', row_version = row_version + 1
                         WHERE hearing_id = :h""")
                .param("d", defendant).param("h", hearingId).update();
    }

    /**
     * The save correlation id in attempt 1.
     *
     * @param hearingId the hearing
     * @return the id
     */
    public static String saveId(final UUID hearingId) {
        return BULK + ":" + hearingId + ":" + DAY + ":1:save";
    }

    /**
     * Records the save as confirmed, as 005 does (004's row contract): DRAFT_SAVED, due now, the
     * claim cleared.
     *
     * @param jdbc      the JDBC client
     * @param hearingId the hearing
     */
    public static void saved(final JdbcClient jdbc, final UUID hearingId) {
        jdbc.sql("""
                        UPDATE bulk_resulting_hearing
                           SET step = 'DRAFT_SAVED', attempts = 0, step_started_at = NULL, failure_code = NULL,
                               failure_detail = NULL, next_attempt_at = now() - interval '1 second',
                               claim_owner = NULL, claim_token = NULL, claim_expires_at = NULL,
                               claim_deadline_at = NULL, row_version = row_version + 1, updated_at = now()
                         WHERE hearing_id = :h""")
                .param("h", hearingId).update();
    }

    /**
     * The share correlation id in attempt 1.
     *
     * @param hearingId the hearing
     * @return the id
     */
    public static String shareId(final UUID hearingId) {
        return BULK + ":" + hearingId + ":" + DAY + ":1:share";
    }

    /**
     * An attendance correlation id in attempt 1.
     *
     * @param hearingId the hearing
     * @param defendant the defendant
     * @return the id
     */
    public static String attendanceId(final UUID hearingId, final UUID defendant) {
        return BULK + ":" + hearingId + ":" + DAY + ":1:att:" + defendant;
    }
}

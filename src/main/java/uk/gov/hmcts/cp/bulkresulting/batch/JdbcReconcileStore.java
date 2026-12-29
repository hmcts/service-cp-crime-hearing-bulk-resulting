package uk.gov.hmcts.cp.bulkresulting.batch;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.reconcile.GiveUpCheckRow;
import uk.gov.hmcts.cp.bulkresulting.reconcile.Park;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunLease;
import uk.gov.hmcts.cp.bulkresulting.reconcile.TakenSlot;
import uk.gov.hmcts.cp.bulkresulting.reconcile.UnconfirmedRow;

/**
 * Reconcile's store over the batch tables (006 plan.md, One run; data-model.md, Timing, Columns used).
 * Its candidate reads are read-only, made outside the fence; every decision made from them is
 * re-checked by the compare-and-set of the write that acts on it. Every time decision is made on the
 * database clock ({@code clock_timestamp()}), never on the instance clock:
 *
 * <ul>
 *   <li>F = {@code COALESCE(first_unconfirmed_at, updated_at)}, L likewise;</li>
 *   <li>the give-up deadline {@code D = GREATEST(F + giveUpBudget, L + eventWait)}, by which the
 *       UNCONFIRMED rows are ordered, then by {@code bulk_id} and {@code hearing_id};</li>
 *   <li>the settle delay passed at {@code L + eventWait}, the budget ended at {@code F + giveUpBudget},
 *       and the verification period ended at {@code given_up_at + verificationPeriod}.</li>
 * </ul>
 *
 * <p>A batch's template line count is read only from a template that is a JSON array; any other
 * template (003 FR-028 lets one through) gives no count (null, never 0), so one such batch never stops
 * the read of every other row.</p>
 *
 * <p>In package {@code batch} so that later writes reach 004's package-private {@code BatchLocks} and
 * {@code BatchRollup}.</p>
 */
public class JdbcReconcileStore implements ReconcileStore {

    private static final String BUDGET = "budgetMillis";
    private static final String WAIT = "waitMillis";
    private static final String NOT_SHARED_UNVERIFIED = "h.status = 'NOT_SHARED' AND h.give_up_check = 'UNVERIFIED'";
    private static final String BULK_ID = "bulk_id";
    private static final String HEARING_ID = "hearing_id";

    private final JdbcClient jdbcClient;
    private final Duration giveUpBudget;
    private final Duration eventWait;
    private final Duration verificationPeriod;

    /**
     * Creates the store.
     *
     * @param jdbcClient         the JDBC client
     * @param giveUpBudget       reconcile's give-up budget
     * @param eventWait          004's event wait: the settle delay
     * @param verificationPeriod how long an unverified give-up is checked
     */
    public JdbcReconcileStore(final JdbcClient jdbcClient, final Duration giveUpBudget, final Duration eventWait,
                              final Duration verificationPeriod) {
        this.jdbcClient = jdbcClient;
        this.giveUpBudget = giveUpBudget;
        this.eventWait = eventWait;
        this.verificationPeriod = verificationPeriod;
    }

    @Override
    public List<UnconfirmedRow> unconfirmed() {
        return jdbcClient.sql("""
                        SELECT h.bulk_id, b.batch_ref, h.hearing_id, h.row_version, h.step, h.attempt,
                               h.version_read, h.read_targets::text AS read_targets, h.confirmed_defendant_ids,
                               cardinality(h.share_correlation_ids) > 0 AS share_sent, h.command_correlation_id,
                               h.failure_code, h.failure_detail, h.resumed_at, x.f, x.l, b.created_by, b.hearing_date,
                               CASE WHEN jsonb_typeof(b.template) = 'array' THEN jsonb_array_length(b.template) END
                                   AS template_lines,
                               EXISTS (SELECT 1 FROM bulk_draft_owner o
                                       WHERE o.hearing_id = h.hearing_id AND o.hearing_day = b.hearing_date
                                         AND o.bulk_id = h.bulk_id AND o.version_written = h.version_read + 1) AS owned,
                               t.now >= x.l + :waitMillis * interval '1 millisecond' AS settle_delay_passed,
                               t.now >= x.f + :budgetMillis * interval '1 millisecond' AS budget_ended,
                               t.now >= x.d AS deadline_passed
                        FROM bulk_resulting_hearing h
                        JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                        CROSS JOIN (SELECT clock_timestamp() AS now) t
                        CROSS JOIN LATERAL (
                            SELECT c.f, c.l, GREATEST(c.f + :budgetMillis * interval '1 millisecond',
                                                      c.l + :waitMillis * interval '1 millisecond') AS d
                            FROM (SELECT COALESCE(h.first_unconfirmed_at, h.updated_at) AS f,
                                         COALESCE(h.last_unconfirmed_at, h.updated_at) AS l) c) x
                        WHERE h.status = 'UNCONFIRMED'
                        ORDER BY x.d, h.bulk_id, h.hearing_id""")
                .param(BUDGET, giveUpBudget.toMillis())
                .param(WAIT, eventWait.toMillis())
                .query((rs, rowNum) -> new UnconfirmedRow(uuid(rs, BULK_ID), uuid(rs, "batch_ref"),
                        uuid(rs, HEARING_ID), rs.getInt("row_version"), step(rs),
                        rs.getInt("attempt"), rs.getObject("version_read", Integer.class), targets(rs),
                        uuids(rs.getArray("confirmed_defendant_ids")), rs.getBoolean("share_sent"),
                        rs.getString("command_correlation_id"), park(rs.getString("failure_code")),
                        rs.getString("failure_detail"), instant(rs, "resumed_at"), instant(rs, "f"), instant(rs, "l"),
                        uuid(rs, "created_by"), rs.getObject("hearing_date", LocalDate.class),
                        rs.getObject("template_lines", Integer.class), rs.getBoolean("owned"), rs.getBoolean("settle_delay_passed"),
                        rs.getBoolean("budget_ended"), rs.getBoolean("deadline_passed")))
                .list();
    }

    @Override
    public List<GiveUpCheckRow> giveUpChecks(final Instant runStart, final int limit) {
        return jdbcClient.sql("""
                        SELECT h.bulk_id, b.batch_ref, h.hearing_id, h.row_version, h.step, h.attempt,
                               h.read_targets::text AS read_targets, h.command_correlation_id, h.failure_detail,
                               h.given_up_at, h.give_up_checked_at, b.created_by, b.hearing_date,
                               CASE WHEN jsonb_typeof(b.template) = 'array' THEN jsonb_array_length(b.template) END
                                   AS template_lines,
                               clock_timestamp() >= h.given_up_at + :periodMillis * interval '1 millisecond'
                                   AS period_ended
                        FROM bulk_resulting_hearing h
                        JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                        WHERE\s""" + NOT_SHARED_UNVERIFIED + """
                          AND h.give_up_checked_at < :runStart
                        ORDER BY h.give_up_checked_at, h.bulk_id, h.hearing_id
                        LIMIT :limit""")
                .param("periodMillis", verificationPeriod.toMillis())
                .param("runStart", OffsetDateTime.ofInstant(runStart, ZoneOffset.UTC))
                .param("limit", limit)
                .query((rs, rowNum) -> new GiveUpCheckRow(uuid(rs, BULK_ID), uuid(rs, "batch_ref"),
                        uuid(rs, HEARING_ID), rs.getInt("row_version"), step(rs), rs.getInt("attempt"), targets(rs),
                        rs.getString("command_correlation_id"), rs.getString("failure_detail"),
                        instant(rs, "given_up_at"), instant(rs, "give_up_checked_at"), uuid(rs, "created_by"),
                        rs.getObject("hearing_date", LocalDate.class), rs.getObject("template_lines", Integer.class),
                        rs.getBoolean("period_ended")))
                .list();
    }

    @Override
    public int unverifiedCount() {
        return jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing h WHERE " + NOT_SHARED_UNVERIFIED)
                .query(Integer.class).single();
    }

    @Override
    public List<TakenSlot> takenSlots() {
        return jdbcClient.sql("""
                        SELECT s.token_id, s.hearing_id, s.bulk_id, s.taken_at,
                               EXISTS (SELECT 1 FROM bulk_resulting_hearing h
                                       WHERE h.inflight_slot = s.token_id
                                         AND h.status IN ('PENDING', 'IN_PROGRESS')) AS recorded
                        FROM bulk_inflight s
                        WHERE s.hearing_id IS NOT NULL
                        ORDER BY s.token_id""")
                .query((rs, rowNum) -> new TakenSlot(rs.getInt("token_id"), uuid(rs, HEARING_ID), uuid(rs, BULK_ID),
                        instant(rs, "taken_at"), rs.getBoolean("recorded")))
                .list();
    }

    @Override
    public boolean freeOrphan(final RunLease lease, final TakenSlot slot) {
        return false;
    }

    private static UUID uuid(final ResultSet rs, final String column) throws SQLException {
        return rs.getObject(column, UUID.class);
    }

    private static Instant instant(final ResultSet rs, final String column) throws SQLException {
        final OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static Step step(final ResultSet rs) throws SQLException {
        final String step = rs.getString("step");
        return step == null ? null : Step.valueOf(step);
    }

    private static Set<UUID> targets(final ResultSet rs) throws SQLException {
        final String json = rs.getString("read_targets");
        return json == null ? Set.of() : ReadTargetsJson.parse(json).offenceIds();
    }

    private static List<UUID> uuids(final Array array) throws SQLException {
        return array == null ? List.of() : Arrays.asList((UUID[]) array.getArray());
    }

    private static Park park(final String failureCode) {
        final Park park;
        if (Park.CONFLICT_PENDING.name().equals(failureCode)) {
            park = Park.CONFLICT_PENDING;
        } else if (Park.ALL_TARGETS_SHARED_PENDING.name().equals(failureCode)) {
            park = Park.ALL_TARGETS_SHARED_PENDING;
        } else {
            park = Park.NONE;
        }
        return park;
    }
}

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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.HearingRowRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.reconcile.GiveUpCheckRow;
import uk.gov.hmcts.cp.bulkresulting.reconcile.Park;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RowDecision;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunCutOffException;
import uk.gov.hmcts.cp.bulkresulting.reconcile.RunFailedException;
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
 * <p>It is also 004's {@link UnconfirmedMove}: the move of a claimed row whose wait ran out, in a
 * transaction of its own (see {@link #moveToUnconfirmed}).</p>
 *
 * <p>In package {@code batch} so that later writes reach 004's package-private {@code BatchLocks} and
 * {@code BatchRollup}.</p>
 */
public class JdbcReconcileStore implements ReconcileStore, UnconfirmedMove {

    private static final Logger LOGGER = LoggerFactory.getLogger(JdbcReconcileStore.class);
    private static final String BULK_ID_PARAM = "bulkId";
    private static final String HEARING_ID_PARAM = "hearingId";
    private static final String TOKEN = "token";
    private static final String SLOT = "slot";
    private static final String SLOT_COLUMN = "inflight_slot";
    /** The one slot a move frees. */
    private static final int ONE_SLOT = 1;
    /**
     * The SQLSTATEs that end the move as lost, as {@code RunFence} reads them: lock not available, statement
     * timeout, deadlock, and the server ending the session at the idle limit.
     */
    private static final Set<String> LOST_TO_A_BOUND = Set.of("55P03", "57014", "40P01", "25P03");
    private static final String BUDGET = "budgetMillis";
    private static final String WAIT = "waitMillis";
    /** A settling write's compare-and-set: the row as read, still UNCONFIRMED; each decision adds its guard. */
    private static final String SETTLE_WHERE = """
             FROM t
            WHERE h.bulk_id = :bulkId AND h.hearing_id = :hearingId AND h.row_version = :version
              AND h.status = 'UNCONFIRMED'""";
    private static final String NOT_SHARED_UNVERIFIED = "h.status = 'NOT_SHARED' AND h.give_up_check = 'UNVERIFIED'";
    private static final String BULK_ID = "bulk_id";
    private static final String HEARING_ID = "hearing_id";

    private final JdbcClient jdbcClient;
    private final TransactionTemplate transactions;
    private final Duration giveUpBudget;
    private final Duration eventWait;
    private final Duration verificationPeriod;
    private final Duration idleLimit;
    private final Duration writeReserve;
    private final RunFence fence;
    private final PipelineObserver pipelineObserver;

    /**
     * Creates the store.
     *
     * @param jdbcClient         the JDBC client
     * @param transactions       the transactions the store's own writes open
     * @param giveUpBudget       reconcile's give-up budget
     * @param eventWait          004's event wait: the settle delay
     * @param verificationPeriod how long an unverified give-up is checked
     * @param idleLimit          004's idle limit: the move's {@code idle_in_transaction_session_timeout}
     * @param writeReserve       004's write reserve: the time past the processing deadline that the move's slot
     *                           release may run to, once its compare-and-set is won
     * @param fence              the fence around each change of a run
     * @param pipelineObserver   004's hook, told of a batch roll-up that changed the batch
     */
    public JdbcReconcileStore(final JdbcClient jdbcClient, final TransactionTemplate transactions,
                              final Duration giveUpBudget, final Duration eventWait, final Duration verificationPeriod,
                              final Duration idleLimit, final Duration writeReserve, final RunFence fence,
                              final PipelineObserver pipelineObserver) {
        this.jdbcClient = jdbcClient;
        this.transactions = transactions;
        this.giveUpBudget = giveUpBudget;
        this.eventWait = eventWait;
        this.verificationPeriod = verificationPeriod;
        this.idleLimit = idleLimit;
        this.writeReserve = writeReserve;
        this.fence = fence;
        this.pipelineObserver = pipelineObserver;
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

    /**
     * {@inheritDoc}
     *
     * <p>One fenced change, in 004's lock order after the fence's lease row: the batch {@code FOR UPDATE},
     * then any slot held for the row (an UNCONFIRMED row records none), then the row {@code FOR UPDATE}, then
     * its compare-and-set on {@code row_version} and {@code status = 'UNCONFIRMED'}, with
     * {@code t = clock_timestamp()} read once, after the row lock (data-model.md, Timing):
     * CONFLICT also re-checks the CONFLICT_PENDING park and the settle delay ({@code t >= L + eventWait}),
     * NOT_ELIGIBLE that the row is not parked ALL_TARGETS_SHARED_PENDING. SUCCESS and SHARED_ELSEWHERE
     * clear the failure and record the sharer and shared time given; CONFLICT clears the code and keeps
     * 005's detail; NOT_ELIGIBLE records NOT_PERMITTED and keeps any detail (from a CONFLICT_PENDING park, 005's;
     * neither the spec nor data-model.md says, so today's behaviour is kept, 006 tasks.md T096f). Every write sets {@code updated_at = now()} and
     * {@code row_version + 1}; then the slot is freed and the batch rolled up (004 FR-014) in the same
     * transaction. A lost compare-and-set writes nothing.</p>
     */
    @Override
    public boolean settle(final RunLease lease, final UnconfirmedRow row, final RowDecision decision) {
        final Write write = write(decision);
        return switch (fence.run(lease, client -> settled(client, row, write))) {
            case Fenced.Done<Boolean> done -> done.value();
            case Fenced.CutOff<Boolean> cutOff -> throw new RunCutOffException(cutOff.reason().name());
            case Fenced.Failed<Boolean> failed -> throw new RunFailedException(failed.sqlState());
        };
    }

    /** The statement's SET clause, its extra guard and its values for one settling decision. */
    // A pattern switch names each variant; CONFLICT carries nothing the write uses.
    @SuppressWarnings("PMD.UnusedLocalVariable")
    private Write write(final RowDecision decision) {
        final Map<String, Object> values = new HashMap<>();
        return switch (decision) {
            case RowDecision.Settle settle -> {
                values.put("status", settle.status().name());
                values.put("sharedBy", settle.sharedBy());
                // Defensive: the decider always gives a shared day, but Settle allows none, written as NULL.
                values.put("sharedAt", settle.sharedAt() == null ? null
                        : OffsetDateTime.ofInstant(settle.sharedAt(), ZoneOffset.UTC));
                yield new Write("""
                        status = :status, failure_code = NULL, failure_detail = NULL,
                        shared_by = CAST(:sharedBy AS uuid), shared_at = CAST(:sharedAt AS timestamptz)""",
                        "", values);
            }
            case RowDecision.Conflict conflict -> {
                values.put(WAIT, eventWait.toMillis());
                yield new Write("status = 'CONFLICT', failure_code = NULL", """

                           AND h.failure_code = 'CONFLICT_PENDING'
                           AND t.t >= COALESCE(h.last_unconfirmed_at, h.updated_at)
                                      + :waitMillis * interval '1 millisecond'""", values);
            }
            case RowDecision.NotEligible notEligible -> {
                values.put("code", notEligible.failureCode().name());
                yield new Write("status = 'NOT_ELIGIBLE', failure_code = :code", """

                           AND h.failure_code IS DISTINCT FROM 'ALL_TARGETS_SHARED_PENDING'""", values);
            }
            default -> throw new IllegalArgumentException("Not a settling decision: "
                    + decision.getClass().getSimpleName());
        };
    }

    /** The change inside the fence: locks, the compare-and-set, then the slot and the roll-up; false when lost. */
    private boolean settled(final JdbcClient client, final UnconfirmedRow row, final Write write) {
        final UUID bulkId = row.bulkId();
        final UUID hearingId = row.hearingId();
        BatchLocks.lockBatch(client, bulkId);
        final boolean heldSlot = BatchLocks.lockSlot(client, bulkId, hearingId);
        // The row lock first, so t, read by the UPDATE below, is read after any wait on it (data-model.md, Timing).
        client.sql("SELECT 1 FROM bulk_resulting_hearing WHERE bulk_id = :bulkId AND hearing_id = :hearingId"
                        + " FOR UPDATE")
                .param(BULK_ID_PARAM, bulkId).param(HEARING_ID_PARAM, hearingId).query(Integer.class).optional();
        JdbcClient.StatementSpec update = client.sql("WITH t AS MATERIALIZED (SELECT clock_timestamp() AS t)"
                        + " UPDATE bulk_resulting_hearing h SET " + write.set()
                        + ", updated_at = now(), row_version = h.row_version + 1" + SETTLE_WHERE + write.guard())
                .param(BULK_ID_PARAM, bulkId).param(HEARING_ID_PARAM, hearingId).param("version", row.rowVersion());
        for (final Map.Entry<String, Object> value : write.values().entrySet()) {
            update = update.param(value.getKey(), value.getValue());
        }
        final boolean applied = update.update() == 1;
        if (applied) {
            BatchRollup.freeSlotAndRollUp(client, bulkId, hearingId, heldSlot, BatchRollup.UNBOUNDED, pipelineObserver);
        }
        return applied;
    }

    /** One settling write: its SET clause, its guard beyond the version and status, and its values. */
    private record Write(String set, String guard, Map<String, Object> values) {
    }

    /**
     * 004's move of a claimed row whose wait ran out to UNCONFIRMED (006 plan.md, Expired waits, steps
     * 1 to 4; FR-003). 004 calls it outside any transaction of its own, so it opens one and bounds it at
     * each boundary as 004's transactions under a claim are (004 plan, Transaction bounds, items 1 and 2):
     * its first statement sets {@code idle_in_transaction_session_timeout} to 004's idle limit, and before
     * each statement {@code lock_timeout} and {@code statement_timeout} are set by the server to what is
     * left of the row's processing deadline, {@code claim_deadline_at - clock_timestamp()} (at least 1 ms),
     * so a wait on one statement is never given again to the next, and a move stalled between two
     * statements has its session ended by the server. Once the compare-and-set is won, the slot release may
     * run to the processing deadline plus 004's write reserve, as 004's writes after theirs may, so a
     * compare-and-set won close to the deadline still leaves time for it; a release ended there is rolled
     * back with the compare-and-set and the move is lost, as below. One difference from 004, deliberate: up
     * to and including the compare-and-set the allowance runs to the processing deadline itself, not to the
     * deadline less the write reserve. The move need not stop early, because it makes no call to hearing and
     * its compare-and-set checks the deadline itself. Its safety does not rest on those bounds but on the
     * compare-and-set, which loses once the processing deadline has passed. It locks the row's slot,
     * then the row, and only then reads {@code t = clock_timestamp()}, so a wait on either lock is never
     * counted as claim time. It never runs under a reconcile run's lease or cutoff: it sets no
     * {@code bulkresulting.run_cutoff} and makes no observer call (004 tells its own hook once this
     * returns true). A statement ended by a lock or statement bound (the processing deadline running out;
     * {@code statement_timeout} is met first, as it counts from the statement's start), a deadlock the
     * database ends, or the server ending the session at the idle limit ({@code 25P03}, as
     * {@code RunFence} classifies it) is rolled back and the move is lost, as on a lost compare-and-set:
     * nothing is written, so 004 ends its run as on any lost write and its claim expires.
     *
     * @param row        the row
     * @param rowVersion the version the worker holds
     * @param claimToken the worker's claim
     * @return whether the move committed
     */
    @Override
    public boolean moveToUnconfirmed(final HearingRowRef row, final int rowVersion, final UUID claimToken) {
        boolean moved;
        try {
            moved = Boolean.TRUE.equals(transactions.execute(status -> {
                final boolean applied = move(row, rowVersion, claimToken);
                if (!applied) {
                    status.setRollbackOnly();
                }
                return applied;
            }));
        } catch (final DataAccessException | TransactionException failure) {
            final String sqlState = RunFence.sqlState(failure);
            if (sqlState == null || !LOST_TO_A_BOUND.contains(sqlState)) {
                throw failure;
            }
            moved = lostToABound(row, sqlState);
        }
        return moved;
    }

    /** A lock, statement or idle bound, or a deadlock, ended the move: rolled back, so lost. */
    private static boolean lostToABound(final HearingRowRef row, final String sqlState) {
        LOGGER.info("Move to UNCONFIRMED not made: hearing={}, sqlState={}, a lock, statement or idle bound or a"
                + " deadlock ended the move; the transaction was rolled back", row.hearingId(), sqlState);
        return false;
    }

    /** Steps 1 to 4 in the caller's transaction; false when lost. */
    private boolean move(final HearingRowRef row, final int rowVersion, final UUID claimToken) {
        final Map<String, Object> keys = Map.of(BULK_ID_PARAM, row.bulkId(), HEARING_ID_PARAM, row.hearingId());
        final List<ReadForMove> read = jdbcClient.sql("""
                        SELECT h.inflight_slot, h.claim_deadline_at,
                               set_config('idle_in_transaction_session_timeout', :idle, true),
                               set_config('lock_timeout', a.allowed, true),
                               set_config('statement_timeout', a.allowed, true)
                        FROM bulk_resulting_hearing h
                        CROSS JOIN LATERAL (
                            SELECT GREATEST(1, CEIL(EXTRACT(EPOCH FROM (h.claim_deadline_at - clock_timestamp()))
                                                    * 1000))::bigint || 'ms' AS allowed) a
                        WHERE h.bulk_id = :bulkId AND h.hearing_id = :hearingId AND h.claim_token = :token""")
                .params(keys).param(TOKEN, claimToken).param("idle", idleLimit.toMillis() + "ms")
                .query((rs, rowNum) -> new ReadForMove(rs.getObject(SLOT_COLUMN, Integer.class),
                        rs.getObject("claim_deadline_at", OffsetDateTime.class)))
                .list();
        boolean applied = false;
        if (!read.isEmpty()) {
            final Integer slot = read.getFirst().slot();
            final OffsetDateTime deadline = read.getFirst().deadline();
            if (slotLocked(keys, slot, deadline) && rowLockedWithSlot(keys, slot, deadline)) {
                pauseAt(PausePoint.AFTER_ROW_LOCK);
                allow(deadline);
                applied = jdbcClient.sql("""
                                WITH t AS MATERIALIZED (SELECT clock_timestamp() AS t)
                                UPDATE bulk_resulting_hearing h
                                   SET status = 'UNCONFIRMED', claim_owner = NULL, claim_token = NULL,
                                       claim_expires_at = NULL, claim_deadline_at = NULL, next_attempt_at = NULL,
                                       inflight_slot = NULL, last_unconfirmed_at = t.t,
                                       first_unconfirmed_at = COALESCE(h.first_unconfirmed_at, t.t),
                                       updated_at = now(), row_version = h.row_version + 1
                                  FROM t
                                 WHERE h.bulk_id = :bulkId AND h.hearing_id = :hearingId AND h.row_version = :version
                                   AND h.status = 'IN_PROGRESS'
                                   AND h.step IN ('DRAFT_SENT', 'ATTENDANCE_SENT', 'SHARE_SENT')
                                   AND h.claim_token = :token AND h.claim_deadline_at > t.t""")
                        .params(keys).param("version", rowVersion).param(TOKEN, claimToken)
                        .update() == 1;
            }
            if (applied && slot != null) {
                allow(deadline.plus(writeReserve));
                freeSlot(keys, slot);
            }
        }
        return applied;
    }

    /**
     * Sets {@code lock_timeout} and {@code statement_timeout} for the next statement to what is left until
     * the given time, computed by the server from {@code clock_timestamp()} (at least 1 ms), so time spent
     * waiting on an earlier statement is never given again (004 plan, Transaction bounds, item 2).
     *
     * @param until when the next statement must have ended: the processing deadline up to and including the
     *              compare-and-set, and the deadline plus the write reserve for the slot release after it (see
     *              {@link #moveToUnconfirmed})
     */
    private void allow(final OffsetDateTime until) {
        jdbcClient.sql("""
                        SELECT set_config('lock_timeout', a.allowed, true), set_config('statement_timeout', a.allowed, true)
                        FROM (SELECT GREATEST(1, CEIL(EXTRACT(EPOCH FROM (CAST(:until AS timestamptz) - clock_timestamp()))
                                                      * 1000))::bigint || 'ms' AS allowed) a""")
                .param("until", until)
                .query((rs, rowNum) -> rowNum)
                .list();
    }

    /**
     * Locks the row's slot, matched on its number and its holder; a row with none has nothing to lock. A
     * slot the row records but does not hold is logged once (the hearing id and the slot number, never the
     * batch id), so a row left like that, which loses every move, is seen.
     */
    private boolean slotLocked(final Map<String, Object> keys, final Integer slot, final OffsetDateTime deadline) {
        boolean locked = true;
        if (slot != null) {
            allow(deadline);
            locked = !jdbcClient.sql("""
                            SELECT token_id FROM bulk_inflight
                            WHERE token_id = :slot AND hearing_id = :hearingId AND bulk_id = :bulkId
                            FOR UPDATE""")
                    .params(keys).param(SLOT, slot)
                    .query(Integer.class).list().isEmpty();
            if (!locked) {
                LOGGER.warn("Move to UNCONFIRMED not made: hearing={}, slot={}, the slot the row records is not held"
                        + " by it; nothing written", keys.get(HEARING_ID_PARAM), slot);
            }
        }
        return locked;
    }

    /** Locks the row and checks that the slot it records is still the one read. */
    private boolean rowLockedWithSlot(final Map<String, Object> keys, final Integer slot,
                                      final OffsetDateTime deadline) {
        allow(deadline);
        final List<HeldSlot> locked = jdbcClient.sql("""
                        SELECT inflight_slot FROM bulk_resulting_hearing
                        WHERE bulk_id = :bulkId AND hearing_id = :hearingId
                        FOR UPDATE""")
                .params(keys)
                .query((rs, rowNum) -> new HeldSlot(rs.getObject(SLOT_COLUMN, Integer.class)))
                .list();
        return !locked.isEmpty() && locked.getFirst().equals(new HeldSlot(slot));
    }

    private void freeSlot(final Map<String, Object> keys, final int slot) {
        final int freed = jdbcClient.sql("""
                        UPDATE bulk_inflight SET bulk_id = NULL, hearing_id = NULL, taken_at = NULL
                        WHERE token_id = :slot AND hearing_id = :hearingId AND bulk_id = :bulkId""")
                .params(keys).param(SLOT, slot)
                .update();
        if (freed != ONE_SLOT) {
            throw new IllegalStateException("A slot release changed " + freed + " rows");
        }
    }

    /** The points of the move at which a test may pause it. */
    public enum PausePoint {
        /** After the slot and the row are locked, before the compare-and-set. */
        AFTER_ROW_LOCK
    }

    /**
     * A test-only pause point: does nothing here, and nothing in the service overrides it, as
     * {@code RunFence.pauseAt}. A suite's subclass overrides it to stall the move between two of its
     * statements. It is given the point only.
     *
     * @param point where the move is
     */
    protected void pauseAt(final PausePoint point) {
        // No pause in the service: only a test's subclass stalls here.
    }

    /** The slot a row records, or none. */
    private record HeldSlot(Integer slot) {
    }

    /** The move's first read: the slot the row records, or none, and the claim's processing deadline. */
    private record ReadForMove(Integer slot, OffsetDateTime deadline) {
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

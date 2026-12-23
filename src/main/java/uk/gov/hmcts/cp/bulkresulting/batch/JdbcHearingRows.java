package uk.gov.hmcts.cp.bulkresulting.batch;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.pipeline.BatchFacts;
import uk.gov.hmcts.cp.bulkresulting.pipeline.DueBatch;
import uk.gov.hmcts.cp.bulkresulting.pipeline.FinalOutcome;
import uk.gov.hmcts.cp.bulkresulting.pipeline.HearingRowRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ClaimKind;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DraftOwners;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.StatusChange;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * The pipeline's row store over {@code bulk_resulting_hearing} and {@code bulk_inflight}, under the
 * row contract (004 contracts/row-contract.md).
 *
 * <p>The claim takes due rows the pipeline can advance: PENDING rows (the first claim moves them to
 * IN_PROGRESS with {@code attempt} 1 and starts the read's budget), IN_PROGRESS rows not yet read
 * (a read backing off) and IN_PROGRESS rows at READ, DRAFT_SENT, DRAFT_SAVED, ATTENDANCE_SENT or
 * SHARE_SENT. Rows holding a slot come first, then the oldest due, then the earlier batch (004 plan, Poll order). It locks
 * the due rows holding a slot, then the free slots it may take, then only as many due rows without a
 * slot as it locked slots, each row with its batch ({@code FOR SHARE}), all with {@code SKIP LOCKED},
 * so it never waits; a row with no slot free stays as it was. Locking the slots before the rows that
 * will take them keeps claims made at once on several instances to the oldest due rows: no claim locks
 * a waiting row it has no slot for, so no other claim skips it for a later one (FR-008, US4 scenario 1). Every later write is a compare-and-set on
 * {@code row_version}, fenced by the claim token and {@code claim_deadline_at > clock_timestamp()}.
 * A final move locks batch, then slot, then makes the fenced compare-and-set its first write, frees
 * the slot and rolls the batch up (FR-012, FR-014), in one transaction. The permission sweep (FR-018b)
 * locks the batch {@code FOR UPDATE} (claims of its rows then skip it), then the slots of the rows
 * not yet past their re-check in slot order, then those rows; validates the initiating claim under
 * the locks before any write; then moves the initiating row by its fenced compare-and-set first and
 * every other row still not past its re-check on the version read under the lock, each slot freed and
 * the batch rolled up, in one transaction. A PENDING row is claimed only when the template pass has
 * admitted its batch; the pass's move (FR-026a) locks the batch {@code FOR UPDATE}, then its due
 * PENDING rows with no live claim and no slot ({@code SKIP LOCKED}), moves each by compare-and-set to
 * TECHNICAL_FAILURE (TEMPLATE_LINK) with no claim, slot or call, and rolls the batch up, in one
 * transaction.</p>
 *
 * <p>Resumed attempt ownership (004 FR-028, plan.md; the ownership rule decided 19 Dec 2026, confirmed
 * 22 Dec 2026: only hearing's correlated draft-saved, applied by 005, records ownership). A row 006 resumed past the save
 * ({@code attempt} &gt; 1, no command id, at DRAFT_SAVED or at ATTENDANCE_SENT with no defendant
 * awaited) has the draft-ownership record checked in the claim transaction, before its first command:
 * read {@code FOR SHARE}, last in the lock order, the one lock the claim may wait for. When it names
 * this batch at the version read plus one, the row is claimed as any other and nothing is written to
 * the record. Otherwise, in the same transaction, the row moves to DRAFT_IN_PROGRESS as a final move:
 * the batch lock upgraded and the row's slot locked, both with {@code SKIP LOCKED} (either busy: the
 * row is left as it was, for a later poll), then the compare-and-set on the version read under the row
 * lock, the slot freed and the batch rolled up; nothing is sent. A save resend at READ is not checked:
 * it has no ownership yet.</p>
 *
 * <p>Transaction bounds (004 plan, Transaction bounds). Every transaction run under a claim (a
 * worker's writes, the pre-send check and the permission sweep) starts by setting
 * {@code idle_in_transaction_session_timeout} to the idle limit, and before each statement checks the
 * worker's monotonic deadline (none left: the transaction is rolled back, nothing written, and the
 * write answered as lost) and sets {@code lock_timeout} and {@code statement_timeout}, in one
 * {@code set_config}, to an allowance the server computes from the claim's processing deadline D and
 * {@code clock_timestamp()}: up to the fenced compare-and-set, D less the write reserve; after it, D
 * plus the write reserve. The fenced compare-and-set is the first write of each such transaction. The
 * claim transaction, which takes every lock with {@code SKIP LOCKED}, and the template pass's list,
 * stored-template read and move, which hold no claim, are bounded once at their start: the idle limit,
 * and the write reserve as {@code lock_timeout} and {@code statement_timeout}.</p>
 */
public class JdbcHearingRows implements HearingRows {

    private static final Logger LOGGER = LoggerFactory.getLogger(JdbcHearingRows.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String ALLOWANCE = """
            (SELECT GREATEST(1, CEIL(EXTRACT(EPOCH FROM (CAST(:deadline AS timestamptz) - clock_timestamp())) * 1000
                                     + :offsetMillis))::bigint || 'ms' AS allowed) allowance""";
    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final String BULK_ID = "bulkId";
    private static final String HEARING_ID = "hearingId";
    private static final String VERSION = "version";
    private static final String TOKEN = "token";
    private static final String BUDGET = "budgetMillis";
    private static final String DETAIL = "detail";
    private static final String WAIT_MILLIS = "waitMillis";
    private static final String RETURNING_VERSION = "\nRETURNING row_version";
    private static final String HEARING_ID_COLUMN = "hearing_id";
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final String LOG_REF = "log_ref";
    private static final String ROW_VERSION = "row_version";
    private static final String ATTEMPT = "attempt";
    private static final String STEP = "step";
    private static final String FENCE = "\n" + """
             WHERE bulk_id = :bulkId AND hearing_id = :hearingId AND row_version = :version
               AND claim_token = :token AND claim_deadline_at > clock_timestamp()""";
    private static final String RELEASE_CLAIM = """
            claim_owner = NULL, claim_token = NULL, claim_expires_at = NULL, claim_deadline_at = NULL,
            row_version = row_version + 1""";

    private final JdbcClient jdbcClient;
    private final TransactionTemplate transactions;
    private final Settings settings;
    private final PipelineObserver observer;
    private final DraftOwners draftOwners;

    /**
     * The store's timings.
     *
     * @param claim              how long a claim lasts
     * @param processingDeadline the processing deadline from the claim, before the claim's expiry
     * @param budget             the step's retry budget
     * @param writeReserve       the time a write may take ({@code lock_timeout}, {@code statement_timeout})
     * @param idleLimit          {@code idle_in_transaction_session_timeout}
     * @param maxInflight        the slots in use, from 1
     */
    public record Settings(Duration claim, Duration processingDeadline, Duration budget, Duration writeReserve,
                           Duration idleLimit, int maxInflight) {
    }

    /**
     * Creates the store with the draft-ownership record a resumed attempt's claim checks.
     *
     * @param jdbcClient   the JDBC client
     * @param transactions the transactions to run in (READ COMMITTED)
     * @param settings     the timings
     * @param observer     the pipeline's hook, called in the claim and final-move transactions and at each
     *                     roll-up that changes the batch
     * @param draftOwners  the draft-ownership record, read in the claim transaction on the same connection
     */
    public JdbcHearingRows(final JdbcClient jdbcClient, final TransactionTemplate transactions,
                           final Settings settings, final PipelineObserver observer, final DraftOwners draftOwners) {
        this.draftOwners = draftOwners;
        this.jdbcClient = jdbcClient;
        this.transactions = new TransactionTemplate(transactions.getTransactionManager(), transactions);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.settings = settings;
        this.observer = observer;
    }

    @Override
    public List<PipelineRow> claim(final String owner, final int limit, final Set<UUID> admitted) {
        final long deadlineNanos = System.nanoTime() + settings.processingDeadline().toNanos();
        return transactions.execute(status -> {
            bound();
            final List<HearingRowRef> holders = due(true, limit, admitted);
            final Deque<Integer> free = holders.size() < limit ? freeSlots(limit - holders.size()) : new ArrayDeque<>();
            final List<HearingRowRef> waiting = free.isEmpty() ? List.of() : due(false, free.size(), admitted);
            final List<PipelineRow> claimed = new ArrayList<>();
            for (final HearingRowRef ref : holders) {
                claimOne(ref, owner, deadlineNanos, free).ifPresent(claimed::add);
            }
            for (final HearingRowRef ref : waiting) {
                claimOne(ref, owner, deadlineNanos, free).ifPresent(claimed::add);
            }
            return claimed;
        });
    }

    /**
     * Locks due rows, with their batches, either those holding a slot or those without one, oldest due
     * first, then the earlier batch, then the {@code bulk_id} and the {@code hearing_id} (004 plan, Poll order).
     */
    private List<HearingRowRef> due(final boolean holdingSlot, final int limit, final Set<UUID> admitted) {
        return jdbcClient.sql("""
                        SELECT h.bulk_id, h.hearing_id
                        FROM bulk_resulting_hearing h
                        JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                        WHERE (h.status = 'PENDING' AND h.step IS NULL AND h.bulk_id = ANY(:admitted)
                               OR h.status = 'IN_PROGRESS'
                                  AND (h.step IS NULL OR h.step IN ('READ', 'DRAFT_SENT', 'DRAFT_SAVED', 'ATTENDANCE_SENT',
                                                                 'SHARE_SENT')))
                          AND h.next_attempt_at <= now()
                          AND (h.claim_token IS NULL OR h.claim_expires_at < now())
                          AND (h.inflight_slot IS NOT NULL) = :holdingSlot
                        ORDER BY h.next_attempt_at, b.created_at, h.bulk_id, h.hearing_id
                        LIMIT :limit
                        FOR UPDATE OF h SKIP LOCKED
                        FOR SHARE OF b SKIP LOCKED""")
                .param("limit", limit)
                .param("holdingSlot", holdingSlot)
                .param("admitted", admitted.toArray(new UUID[0]))
                .query((rs, rowNum) -> new HearingRowRef(rs.getObject("bulk_id", UUID.class),
                        rs.getObject(HEARING_ID_COLUMN, UUID.class)))
                .list();
    }

    /** Locks up to the given number of free slots numbered at or below this instance's cap, lowest first. */
    private Deque<Integer> freeSlots(final int most) {
        return new ArrayDeque<>(jdbcClient.sql("""
                        SELECT token_id FROM bulk_inflight
                        WHERE hearing_id IS NULL AND token_id <= :max
                        ORDER BY token_id LIMIT :most
                        FOR UPDATE SKIP LOCKED""")
                .param("max", settings.maxInflight())
                .param("most", most)
                .query(Integer.class)
                .list());
    }

    @Override
    public List<DueBatch> duePendingBatches(final int limit, final Set<UUID> skipped) {
        return inTransaction(() -> jdbcClient.sql("""
                        SELECT h.bulk_id, COALESCE(b.batch_ref, b.bulk_id) AS log_ref
                        FROM bulk_resulting_hearing h
                        JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                        WHERE h.status = 'PENDING' AND h.next_attempt_at <= now()
                          AND (h.claim_token IS NULL OR h.claim_expires_at < now())
                          AND NOT h.bulk_id = ANY(:skipped)
                        GROUP BY h.bulk_id, b.batch_ref, b.bulk_id, b.created_at
                        ORDER BY min(h.next_attempt_at), b.created_at, h.bulk_id
                        LIMIT :limit""")
                .param("limit", limit)
                .param("skipped", skipped.toArray(new UUID[0]))
                .query((rs, rowNum) -> new DueBatch(rs.getObject("bulk_id", UUID.class),
                        rs.getObject(LOG_REF, UUID.class)))
                .list());
    }

    /**
     * The stored template's links: each line's {@code lineId} and {@code childLineIds}, as 003 wrote
     * them; a line id or link that is not a UUID string is a store fault, answered empty.
     */
    @Override
    @SuppressWarnings("PMD.AvoidInstantiatingObjectsInLoops")
    public Optional<List<TemplateLine>> storedTemplate(final UUID bulkId) {
        final String json = inTransaction(() -> jdbcClient.sql(
                        "SELECT template::text FROM bulk_resulting WHERE bulk_id = :bulkId")
                .param(BULK_ID, bulkId).query(String.class).single());
        final List<TemplateLine> lines = new ArrayList<>();
        final Iterator<JsonNode> each = MAPPER.readTree(json).iterator();
        boolean readable = true;
        while (readable && each.hasNext()) {
            final JsonNode line = each.next();
            final List<JsonNode> links = new ArrayList<>();
            line.path("childLineIds").forEach(links::add);
            final JsonNode lineId = line.path("lineId");
            final boolean noId = lineId.isMissingNode() || lineId.isNull();
            readable = links.stream().allMatch(JdbcHearingRows::isUuid) && (noId || isUuid(lineId));
            if (readable) {
                lines.add(new TemplateLine(noId ? null : UUID.fromString(lineId.asString()),
                        links.stream().map(link -> UUID.fromString(link.asString())).toList(),
                        null, null, null, null, null, null, null, null));
            }
        }
        return readable ? Optional.of(lines) : Optional.empty();
    }

    private static boolean isUuid(final JsonNode node) {
        return node.isString() && UUID_TEXT.matcher(node.asString()).matches();
    }

    @Override
    @SuppressWarnings("PMD.AvoidInstantiatingObjectsInLoops") // one hook argument per row moved
    public int failTemplateLink(final UUID bulkId) {
        return inTransaction(() -> {
            jdbcClient.sql("SELECT bulk_id FROM bulk_resulting WHERE bulk_id = :bulkId FOR UPDATE")
                    .param(BULK_ID, bulkId).query(UUID.class).single();
            final List<DueRow> due = jdbcClient.sql("""
                            SELECT h.hearing_id, h.row_version, h.attempt, h.failure_detail,
                                   COALESCE(b.batch_ref, b.bulk_id) AS log_ref
                            FROM bulk_resulting_hearing h JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                            WHERE h.bulk_id = :bulkId AND h.status = 'PENDING' AND h.inflight_slot IS NULL
                              AND h.next_attempt_at <= now()
                              AND (h.claim_token IS NULL OR h.claim_expires_at < clock_timestamp())
                            ORDER BY h.hearing_id
                            FOR UPDATE OF h SKIP LOCKED""")
                    .param(BULK_ID, bulkId)
                    .query((rs, rowNum) -> new DueRow(rs.getObject(HEARING_ID_COLUMN, UUID.class), rs.getInt(ROW_VERSION),
                            rs.getInt(ATTEMPT), rs.getString("failure_detail"), rs.getObject(LOG_REF, UUID.class)))
                    .list();
            for (final DueRow row : due) {
                BatchRollup.exactlyOne(jdbcClient.sql("""
                                UPDATE bulk_resulting_hearing
                                   SET status = 'TECHNICAL_FAILURE', failure_code = 'TEMPLATE_LINK',
                                       next_attempt_at = NULL, updated_at = now(),
                                """ + RELEASE_CLAIM + """

                                 WHERE bulk_id = :bulkId AND hearing_id = :hearingId AND row_version = :version
                                   AND status = 'PENDING' AND inflight_slot IS NULL
                                   AND (claim_token IS NULL OR claim_expires_at < clock_timestamp())""")
                        .param(BULK_ID, bulkId)
                        .param(HEARING_ID, row.hearingId())
                        .param(VERSION, row.rowVersion())
                        .update(), "template pass");
                observer.finalMove(new StatusChange(StatusChange.WORKER, new BulkRef(bulkId, row.logRef()),
                        row.hearingId(), "PENDING", "TECHNICAL_FAILURE", null, row.attempt(), null, "TEMPLATE_LINK",
                        row.failureDetail()));
            }
            if (!due.isEmpty()) {
                BatchRollup.rollUp(jdbcClient, bulkId, BatchRollup.UNBOUNDED, observer);
            }
            return due.size();
        });
    }

    private Optional<PipelineRow> claimOne(final HearingRowRef ref, final String owner, final long deadlineNanos,
                                           final Deque<Integer> free) {
        final ClaimedFrom from = jdbcClient.sql("""
                        SELECT h.inflight_slot, h.status = 'PENDING' AS pending, h.claim_token IS NOT NULL AS expired,
                               h.status = 'IN_PROGRESS' AND h.attempt > 1 AND h.command_correlation_id IS NULL
                                   AND (h.step = 'DRAFT_SAVED'
                                        OR h.step = 'ATTENDANCE_SENT' AND h.pending_defendant_id IS NULL) AS resumed,
                               h.row_version, h.version_read, h.step, h.attempt, b.hearing_date,
                               COALESCE(b.batch_ref, b.bulk_id) AS log_ref
                        FROM bulk_resulting_hearing h JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                        WHERE h.bulk_id = :bulkId AND h.hearing_id = :hearingId""")
                .param(BULK_ID, ref.bulkId())
                .param(HEARING_ID, ref.hearingId())
                .query((rs, rowNum) -> new ClaimedFrom(Optional.ofNullable(rs.getObject("inflight_slot", Integer.class)),
                        rs.getBoolean("pending"), rs.getBoolean("expired"),
                        rs.getBoolean("resumed") ? new Resumed(rs.getInt(ROW_VERSION),
                                rs.getObject("version_read", Integer.class), Step.valueOf(rs.getString(STEP)),
                                rs.getInt(ATTEMPT), rs.getObject("hearing_date", LocalDate.class),
                                rs.getObject(LOG_REF, UUID.class)) : null))
                .single();
        Optional<PipelineRow> claimed = Optional.empty();
        if (from.resumed() == null || ownsDraft(ref, from.resumed())) {
            final Optional<Integer> slot = from.slot().isPresent() ? from.slot() : takeSlot(ref, free);
            claimed = slot.map(token -> claimed(ref, owner, deadlineNanos, token, from));
        } else {
            notOwned(ref, from);
        }
        return claimed;
    }

    /**
     * The resumed attempt's check: the record names this batch at the version read plus one. The record's
     * {@code FOR SHARE} read is the one wait in the claim transaction, bounded by its {@code lock_timeout}
     * (the write reserve): a record held past it ends this poll's claim with the error, and the next poll
     * claims again.
     */
    private boolean ownsDraft(final HearingRowRef ref, final Resumed resumed) {
        return resumed.versionRead() != null && draftOwners.namesBatchAt(ref.hearingId(), resumed.hearingDate(),
                ref.bulkId(), resumed.versionRead() + 1);
    }

    /**
     * A resumed attempt whose draft the record does not show as this batch's: DRAFT_IN_PROGRESS as a
     * final move in the claim transaction, nothing sent. The batch and slot locks are taken with
     * {@code SKIP LOCKED}, so the claim still waits for nothing but the record; either busy, the row is
     * left as it was for a later poll.
     */
    private void notOwned(final HearingRowRef ref, final ClaimedFrom from) {
        final boolean batchLocked = jdbcClient.sql(
                        "SELECT bulk_id FROM bulk_resulting WHERE bulk_id = :bulkId FOR UPDATE SKIP LOCKED")
                .param(BULK_ID, ref.bulkId()).query(UUID.class).optional().isPresent();
        final boolean slotLocked = batchLocked && (from.slot().isEmpty() || jdbcClient.sql("""
                        SELECT token_id FROM bulk_inflight
                        WHERE token_id = :slot AND bulk_id = :bulkId AND hearing_id = :hearingId
                        FOR UPDATE SKIP LOCKED""")
                .param("slot", from.slot().get())
                .param(BULK_ID, ref.bulkId())
                .param(HEARING_ID, ref.hearingId())
                .query(Integer.class).optional().isPresent());
        if (slotLocked) {
            final Resumed resumed = from.resumed();
            BatchRollup.exactlyOne(jdbcClient.sql("""
                            UPDATE bulk_resulting_hearing
                               SET status = 'DRAFT_IN_PROGRESS', failure_code = NULL, failure_detail = NULL,
                                   next_attempt_at = NULL, inflight_slot = NULL, updated_at = now(),
                            """ + RELEASE_CLAIM + """

                             WHERE bulk_id = :bulkId AND hearing_id = :hearingId AND row_version = :version""")
                    .param(BULK_ID, ref.bulkId())
                    .param(HEARING_ID, ref.hearingId())
                    .param(VERSION, resumed.rowVersion())
                    .update(), "resumed ownership move");
            LOGGER.info("Resumed attempt not shown as the batch's draft: batch={}, hearing={}, moved to"
                    + " DRAFT_IN_PROGRESS with nothing sent", resumed.logRef(), ref.hearingId());
            observer.finalMove(new StatusChange(StatusChange.WORKER, new BulkRef(ref.bulkId(), resumed.logRef()),
                    ref.hearingId(), IN_PROGRESS, FinalOutcome.DRAFT_IN_PROGRESS.status(), resumed.step(),
                    resumed.attempt(), null, null, null));
            BatchRollup.freeSlotAndRollUp(jdbcClient, ref.bulkId(), ref.hearingId(), from.slot().isPresent(),
                    BatchRollup.UNBOUNDED, observer);
        }
    }

    /** Claims one row on its slot and tells the hook, in the claim transaction. */
    private PipelineRow claimed(final HearingRowRef ref, final String owner, final long deadlineNanos, final int token,
                                final ClaimedFrom from) {
        final List<OffsetDateTime> claimedAt = new ArrayList<>(1);
        final PipelineRow row = jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing h
                           SET status = 'IN_PROGRESS',
                               attempt = CASE WHEN h.status = 'PENDING' THEN 1 ELSE h.attempt END,
                               attempts = CASE WHEN h.status = 'PENDING' THEN 0 ELSE h.attempts END,
                               step_started_at = CASE WHEN h.status = 'PENDING' THEN now() ELSE h.step_started_at END,
                               updated_at = CASE WHEN h.status = 'PENDING' THEN now() ELSE h.updated_at END,
                               claim_owner = :owner, claim_token = :token,
                               claim_expires_at = clock_timestamp() + :claimMillis * interval '1 millisecond',
                               claim_deadline_at = clock_timestamp() + :deadlineMillis * interval '1 millisecond',
                               inflight_slot = :slot, row_version = h.row_version + 1
                          FROM bulk_resulting b
                         WHERE b.bulk_id = h.bulk_id AND h.bulk_id = :bulkId AND h.hearing_id = :hearingId
                        RETURNING h.bulk_id, h.hearing_id, h.row_version, h.claim_token, h.step, h.attempt,
                                  h.attempts, h.pending_defendant_id, h.confirmed_defendant_ids,
                                  h.command_correlation_id, h.repeat_used_correlation_id, h.read_targets::text
                                  AS read_targets, h.inflight_slot,
                                  (h.step_started_at IS NOT NULL
                                   AND now() >= h.step_started_at + :budgetMillis * interval '1 millisecond')
                                  AS budget_spent, h.recheck_passed_at IS NOT NULL AS recheck_passed,
                                  b.created_by, b.hearing_date, b.attendance_type, COALESCE(b.batch_ref, b.bulk_id)
                                  AS log_ref, b.court_centre_id, jsonb_array_length(b.template) AS template_lines,
                                  h.claim_deadline_at, CEIL(EXTRACT(EPOCH FROM clock_timestamp() - h.step_started_at)
                                  * 1000)::bigint AS step_age_millis, clock_timestamp() AS claimed_at, h.version_read""")
                .param("owner", owner)
                .param(TOKEN, UUID.randomUUID())
                .param("claimMillis", settings.claim().toMillis())
                .param("deadlineMillis", settings.processingDeadline().toMillis())
                .param("slot", token)
                .param(BULK_ID, ref.bulkId())
                .param(HEARING_ID, ref.hearingId())
                .param(BUDGET, settings.budget().toMillis())
                .query((rs, rowNum) -> {
                    claimedAt.add(rs.getObject("claimed_at", OffsetDateTime.class));
                    return row(rs, deadlineNanos);
                })
                .single();
        observer.claimed(new BulkRef(ref.bulkId(), row.batch().logRef()), ref.hearingId(), from.kind(),
                from.slot().isPresent(), claimedAt.getFirst());
        return row;
    }

    /**
     * A row as found by the claim before it is claimed: its slot, whether PENDING or under an expired
     * claim, and, for an attempt 006 resumed past the save, what its ownership check needs (else null).
     */
    private record ClaimedFrom(Optional<Integer> slot, boolean pending, boolean expired, Resumed resumed) {

        private ClaimKind kind() {
            final ClaimKind kind;
            if (pending) {
                kind = ClaimKind.FIRST;
            } else if (expired) {
                kind = ClaimKind.EXPIRED_RETAKEN;
            } else {
                kind = ClaimKind.RESUME;
            }
            return kind;
        }
    }

    /** A resumed attempt's row as the claim reads it under the row lock. */
    private record Resumed(int rowVersion, Integer versionRead, Step step, int attempt, LocalDate hearingDate,
                           UUID logRef) {
    }

    /** A due PENDING row as the template pass's move locks it. */
    private record DueRow(UUID hearingId, int rowVersion, int attempt, String failureDetail, UUID logRef) {
    }

    /** Takes the next of the free slots this claim has locked, if any is left. */
    private Optional<Integer> takeSlot(final HearingRowRef ref, final Deque<Integer> free) {
        final Optional<Integer> slot = Optional.ofNullable(free.poll());
        slot.ifPresent(token -> BatchRollup.exactlyOne(jdbcClient.sql("""
                        UPDATE bulk_inflight SET bulk_id = :bulkId, hearing_id = :hearingId, taken_at = now()
                        WHERE token_id = :slot AND hearing_id IS NULL""")
                .param(BULK_ID, ref.bulkId())
                .param(HEARING_ID, ref.hearingId())
                .param("slot", token)
                .update(), "slot take"));
        return slot;
    }

    private static PipelineRow row(final ResultSet rs, final long deadlineNanos) throws SQLException {
        final String step = rs.getString(STEP);
        return new PipelineRow(new HearingRowRef(rs.getObject("bulk_id", UUID.class),
                rs.getObject(HEARING_ID_COLUMN, UUID.class)),
                rs.getInt(ROW_VERSION), rs.getObject("claim_token", UUID.class),
                step == null ? null : Step.valueOf(step), rs.getInt(ATTEMPT), rs.getInt("attempts"),
                rs.getObject("pending_defendant_id", UUID.class), uuids(rs.getArray("confirmed_defendant_ids")),
                rs.getString("command_correlation_id"), rs.getString("repeat_used_correlation_id"),
                step == null ? new ReadTargets(List.of()) : readTargets(rs.getString("read_targets")),
                rs.getInt("inflight_slot"), rs.getBoolean("budget_spent"), rs.getBoolean("recheck_passed"),
                new BatchFacts(rs.getObject("created_by", UUID.class), rs.getObject("hearing_date", LocalDate.class),
                        AttendanceType.fromValue(rs.getString("attendance_type")),
                        rs.getObject(LOG_REF, UUID.class), rs.getObject("court_centre_id", UUID.class),
                        rs.getInt("template_lines")),
                rs.getObject("claim_deadline_at", OffsetDateTime.class), deadlineNanos,
                rs.getObject("step_age_millis") == null ? null : Duration.ofMillis(rs.getLong("step_age_millis")),
                rs.getObject("version_read", Integer.class));
    }

    private static List<UUID> uuids(final Array array) throws SQLException {
        return array == null ? List.of() : Arrays.asList((UUID[]) array.getArray());
    }

    /**
     * Reads {@code read_targets}; a row with a step has been read and always has one, so a missing or
     * malformed value is a store fault. A row not yet read has none and is given no targets.
     */
    private static ReadTargets readTargets(final String json) {
        if (json == null) {
            throw new IllegalStateException("A row that has been read has no read targets");
        }
        return ReadTargetsJson.parse(json);
    }

    @Override
    public Optional<Integer> recordAttendanceSent(final PipelineRow row, final String correlationId,
                                                  final UUID defendantId, final Duration eventWait) {
        return underClaim(row, Optional.empty(), bounds -> jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET step = 'ATTENDANCE_SENT', pending_defendant_id = :defendantId,
                               attempts = CASE WHEN command_correlation_id IS DISTINCT FROM :correlationId
                                               THEN 0 ELSE attempts END,
                               step_started_at = CASE WHEN command_correlation_id IS DISTINCT FROM :correlationId
                                                      THEN now() ELSE step_started_at END,
                               command_correlation_id = :correlationId,
                               next_attempt_at = now() + :waitMillis * interval '1 millisecond',
                               row_version = row_version + 1, updated_at = now()""" + FENCE + RETURNING_VERSION)
                .param("defendantId", defendantId)
                .param("correlationId", correlationId)
                .param(WAIT_MILLIS, eventWait.toMillis())
                .params(fenceParams(row, row.rowVersion()))
                .query(Integer.class)
                .optional());
    }

    /**
     * The save's (b): step DRAFT_SENT, its id current. A new id starts the save's budget unless a back-off
     * of the step (its reference data read or the re-check) already started it: FR-035's 15 minutes run
     * from the start of the step (row contract).
     */
    @Override
    public Optional<Integer> recordSaveSent(final PipelineRow row, final String correlationId,
                                            final Duration eventWait) {
        return underClaim(row, Optional.empty(), bounds -> jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET step = 'DRAFT_SENT', pending_defendant_id = NULL,
                               attempts = CASE WHEN command_correlation_id IS DISTINCT FROM :correlationId
                                               THEN 0 ELSE attempts END,
                               step_started_at = CASE WHEN command_correlation_id IS DISTINCT FROM :correlationId
                                                      THEN COALESCE(step_started_at, now())
                                                      ELSE step_started_at END,
                               command_correlation_id = :correlationId,
                               next_attempt_at = now() + :waitMillis * interval '1 millisecond',
                               row_version = row_version + 1, updated_at = now()""" + FENCE + RETURNING_VERSION)
                .param("correlationId", correlationId)
                .param(WAIT_MILLIS, eventWait.toMillis())
                .params(fenceParams(row, row.rowVersion()))
                .query(Integer.class)
                .optional());
    }

    /**
     * The share's (b): its id is added to {@code share_correlation_ids} unless already there (FR-017a),
     * as the share may reach hearing from this commit on.
     */
    @Override
    public Optional<Integer> recordShareSent(final PipelineRow row, final String correlationId,
                                             final Duration eventWait) {
        return underClaim(row, Optional.empty(), bounds -> jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET step = 'SHARE_SENT', pending_defendant_id = NULL,
                               attempts = CASE WHEN command_correlation_id IS DISTINCT FROM :correlationId
                                               THEN 0 ELSE attempts END,
                               step_started_at = CASE WHEN command_correlation_id IS DISTINCT FROM :correlationId
                                                      THEN now() ELSE step_started_at END,
                               command_correlation_id = :correlationId,
                               share_correlation_ids = CASE WHEN :correlationId = ANY(share_correlation_ids)
                                                            THEN share_correlation_ids
                                                            ELSE array_append(share_correlation_ids, CAST(:correlationId AS text))
                                                       END,
                               next_attempt_at = now() + :waitMillis * interval '1 millisecond',
                               row_version = row_version + 1, updated_at = now()""" + FENCE + RETURNING_VERSION)
                .param("correlationId", correlationId)
                .param(WAIT_MILLIS, eventWait.toMillis())
                .params(fenceParams(row, row.rowVersion()))
                .query(Integer.class)
                .optional());
    }

    @Override
    public Optional<Integer> recordRepeatSent(final PipelineRow row, final Duration eventWait) {
        return underClaim(row, Optional.empty(), bounds -> jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET repeat_used_correlation_id = command_correlation_id,
                               next_attempt_at = now() + :waitMillis * interval '1 millisecond',
                               row_version = row_version + 1""" + FENCE + RETURNING_VERSION)
                .param(WAIT_MILLIS, eventWait.toMillis())
                .params(fenceParams(row, row.rowVersion()))
                .query(Integer.class)
                .optional());
    }

    @Override
    public boolean mayStillSend(final PipelineRow row, final int version, final boolean retry,
                                final Duration timeLeftNeeded) {
        return underClaim(row, false, bounds -> jdbcClient.sql("""
                        SELECT count(*) FROM bulk_resulting_hearing""" + FENCE + """

                           AND claim_deadline_at > clock_timestamp() + :timeLeftMillis * interval '1 millisecond'
                           AND (NOT :retry OR step_started_at IS NULL
                                OR clock_timestamp() < step_started_at + :budgetMillis * interval '1 millisecond')""")
                .param("timeLeftMillis", timeLeftNeeded.toMillis())
                .param("retry", retry)
                .param(BUDGET, settings.budget().toMillis())
                .params(fenceParams(row, version))
                .query(Integer.class)
                .single() == 1);
    }

    @Override
    public boolean release(final PipelineRow row, final int version) {
        return underClaim(row, false, bounds -> jdbcClient.sql(
                        "UPDATE bulk_resulting_hearing SET " + RELEASE_CLAIM + FENCE)
                .params(fenceParams(row, version))
                .update() == 1);
    }

    @Override
    public boolean waitAgain(final PipelineRow row, final Duration delay) {
        return underClaim(row, false, bounds -> jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET next_attempt_at = now() + :delayMillis * interval '1 millisecond',
                        """ + RELEASE_CLAIM + FENCE)
                .param("delayMillis", delay.toMillis())
                .params(fenceParams(row, row.rowVersion()))
                .update() == 1);
    }

    /**
     * A share's rollback also drops its id from {@code share_correlation_ids} (row contract, Rollback):
     * the step and id the share's (b) wrote are the row's as the update reads it, and every earlier try
     * of that id was shown not sent too, or there would be no retry. Other share ids are kept.
     */
    @Override
    public boolean rollBackNotSent(final PipelineRow row, final int version, final Duration delay,
                                   final Duration budget, final String detail) {
        return underClaim(row, false, bounds -> jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET share_correlation_ids = CASE WHEN step = 'SHARE_SENT'
                                                            THEN array_remove(share_correlation_ids, command_correlation_id)
                                                            ELSE share_correlation_ids END,
                               step = :step, pending_defendant_id = :pending, repeat_used_correlation_id = :marker,
                               attempts = attempts + 1, failure_detail = :detail, updated_at = now(),
                               next_attempt_at = LEAST(now() + :delayMillis * interval '1 millisecond',
                                                       step_started_at + :budgetMillis * interval '1 millisecond'),
                        """ + RELEASE_CLAIM + FENCE)
                .param(STEP, row.step() == null ? null : row.step().name())
                .param("pending", row.pendingDefendantId())
                .param("marker", row.repeatUsedCorrelationId())
                .param(DETAIL, detail)
                .param("delayMillis", delay.toMillis())
                .param(BUDGET, budget.toMillis())
                .params(fenceParams(row, version))
                .update() == 1);
    }

    @Override
    public boolean finish(final PipelineRow row, final int version, final FinalOutcome outcome, final String detail) {
        if (FinalOutcome.SUCCESS.status().equals(outcome.status())) {
            throw new IllegalArgumentException("SUCCESS is written by finishSuccess, with the submitter and day");
        }
        return finalMove(row, version, outcome.status(), outcome.failureCode(), """
                        status = :status, failure_code = CAST(:code AS text),
                        failure_detail = CASE WHEN CAST(:code AS text) IS NULL THEN NULL
                                              ELSE COALESCE(CAST(:detail AS text), failure_detail) END,""",
                Map.of("status", outcome.status()), nullable("code", outcome.failureCode(), DETAIL, detail));
    }

    @Override
    public boolean finishShared(final PipelineRow row, final int version, final UUID sharedBy,
                                final LocalDate sharedOn) {
        return finalMove(row, version, "SHARED_ELSEWHERE", null, """
                        status = 'SHARED_ELSEWHERE', failure_code = NULL, failure_detail = NULL,
                        shared_by = CAST(:sharedBy AS uuid),
                        shared_at = CAST(:sharedOn AS date)::timestamp AT TIME ZONE 'Europe/London',""",
                Map.of(), nullable("sharedBy", sharedBy, "sharedOn", sharedOn));
    }

    @Override
    public boolean finishSuccess(final PipelineRow row, final int version, final LocalDate sharedOn) {
        return finalMove(row, version, FinalOutcome.SUCCESS.status(), null, """
                        status = 'SUCCESS', failure_code = NULL, failure_detail = NULL,
                        shared_by = (SELECT created_by FROM bulk_resulting WHERE bulk_id = :bulkId),
                        shared_at = CAST(:sharedOn AS date)::timestamp AT TIME ZONE 'Europe/London',""",
                Map.of("sharedOn", sharedOn), Map.of());
    }

    /**
     * A final move (FR-012, FR-014): batch locked, then the row's slot, then the fenced
     * compare-and-set as the first write, then the slot freed and the batch rolled up, in one
     * transaction.
     */
    @SuppressWarnings("checkstyle:ParameterNumber")
    private boolean finalMove(final PipelineRow row, final int version, final String toStatus, final String failureCode,
                              final String set, final Map<String, Object> params,
                              final Map<String, Object> nullableParams) {
        return underClaim(row, false, bounds -> {
            final UUID bulkId = row.ref().bulkId();
            final UUID hearingId = row.ref().hearingId();
            BatchLocks.lockBatch(jdbcClient, bulkId);
            bounds.next();
            final boolean heldSlot = BatchLocks.lockSlot(jdbcClient, bulkId, hearingId);
            JdbcClient.StatementSpec update = jdbcClient.sql("UPDATE bulk_resulting_hearing SET " + set + """

                            next_attempt_at = NULL, inflight_slot = NULL, updated_at = now(),
                            """ + RELEASE_CLAIM + FENCE + """

                            RETURNING failure_detail""")
                    .params(params)
                    .params(fenceParams(row, version));
            for (final Map.Entry<String, Object> param : nullableParams.entrySet()) {
                update = update.param(param.getKey(), param.getValue());
            }
            bounds.next();
            final List<Optional<String>> written = update.query((rs, rowNum) -> Optional.ofNullable(
                    rs.getString("failure_detail"))).list();
            final boolean moved = written.size() == 1;
            if (moved) {
                bounds.casMade();
                observer.finalMove(new StatusChange(StatusChange.WORKER, bulkRef(row), hearingId, IN_PROGRESS, toStatus,
                        row.step(), row.attempt(), null, failureCode, written.getFirst().orElse(null)));
                BatchRollup.freeSlotAndRollUp(jdbcClient, bulkId, hearingId, heldSlot, bounds::next, observer);
            }
            return moved;
        });
    }

    @Override
    public int withdrawPermission(final PipelineRow row, final String detail) {
        return underClaim(row, 0, bounds -> {
            final UUID bulkId = row.ref().bulkId();
            final UUID initiating = row.ref().hearingId();
            jdbcClient.sql("SELECT bulk_id FROM bulk_resulting WHERE bulk_id = :bulkId FOR UPDATE")
                    .param(BULK_ID, bulkId).query(UUID.class).single();
            bounds.next();
            final List<UUID> candidates = new ArrayList<>(jdbcClient.sql("""
                            SELECT hearing_id FROM bulk_resulting_hearing
                            WHERE bulk_id = :bulkId AND hearing_id <> :hearingId
                              AND status IN ('PENDING', 'IN_PROGRESS') AND recheck_passed_at IS NULL""")
                    .param(BULK_ID, bulkId).param(HEARING_ID, initiating).query(UUID.class).list());
            candidates.add(initiating);
            bounds.next();
            final List<UUID> slotHolders = jdbcClient.sql("""
                            SELECT hearing_id FROM bulk_inflight
                            WHERE bulk_id = :bulkId AND hearing_id IN (:ids) ORDER BY token_id FOR UPDATE""")
                    .param(BULK_ID, bulkId).param("ids", candidates).query(UUID.class).list();
            bounds.next();
            final List<LockedRow> locked = jdbcClient.sql("""
                            SELECT hearing_id, row_version, status, step, recheck_passed_at IS NULL AS unpassed,
                                   claim_token, claim_deadline_at > clock_timestamp() AS live, attempt
                            FROM bulk_resulting_hearing
                            WHERE bulk_id = :bulkId AND hearing_id IN (:ids) ORDER BY hearing_id FOR UPDATE""")
                    .param(BULK_ID, bulkId).param("ids", candidates)
                    .query((rs, rowNum) -> new LockedRow(rs.getObject(HEARING_ID_COLUMN, UUID.class),
                            rs.getInt(ROW_VERSION), rs.getString("status"), rs.getString(STEP),
                            rs.getBoolean("unpassed"), rs.getObject("claim_token", UUID.class),
                            rs.getBoolean("live"), rs.getInt(ATTEMPT)))
                    .list();
            int moved = 0;
            if (locked.stream().anyMatch(candidate -> candidate.isStillClaimedAsJudged(row))
                    && withdraw(bounds, bulkId, initiating, row.rowVersion(), detail, row.claimToken()) == 1) {
                bounds.casMade();
                observer.finalMove(withdrawn(row, initiating, IN_PROGRESS, row.step(), row.attempt(), detail));
                BatchRollup.freeSlot(jdbcClient, bulkId, initiating, slotHolders.contains(initiating), bounds::next);
                moved = 1;
                for (final LockedRow other : locked) {
                    if (!other.hearingId().equals(initiating) && other.notYetPastRecheck()) {
                        BatchRollup.exactlyOne(withdraw(bounds, bulkId, other.hearingId(), other.rowVersion(), detail,
                                null), "permission sweep");
                        observer.finalMove(withdrawn(row, other.hearingId(), other.status(),
                                other.step() == null ? null : Step.valueOf(other.step()), other.attempt(), detail));
                        BatchRollup.freeSlot(jdbcClient, bulkId, other.hearingId(),
                                slotHolders.contains(other.hearingId()), bounds::next);
                        moved++;
                    }
                }
                BatchRollup.rollUp(jdbcClient, bulkId, bounds::next, observer);
            }
            return moved;
        });
    }

    /**
     * One row to NOT_ELIGIBLE (PERMISSION_WITHDRAWN) by compare-and-set: the initiating row fenced by
     * the worker's claim and deadline; any other on the version read under the sweep's lock, its claim
     * cleared, so its worker's later write is lost.
     */
    private int withdraw(final Bounds bounds, final UUID bulkId, final UUID hearingId, final int version,
                         final String detail, final UUID token) {
        bounds.next();
        final String where = token == null
                ? "\n WHERE bulk_id = :bulkId AND hearing_id = :hearingId AND row_version = :version"
                : FENCE;
        JdbcClient.StatementSpec update = jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET status = 'NOT_ELIGIBLE', failure_code = 'PERMISSION_WITHDRAWN', failure_detail = :detail,
                               next_attempt_at = NULL, inflight_slot = NULL, updated_at = now(),
                        """ + RELEASE_CLAIM + where)
                .param(DETAIL, detail)
                .param(BULK_ID, bulkId)
                .param(HEARING_ID, hearingId)
                .param(VERSION, version);
        if (token != null) {
            update = update.param(TOKEN, token);
        }
        return update.update();
    }

    private static StatusChange withdrawn(final PipelineRow initiating, final UUID hearingId, final String fromStatus,
                                          final Step step, final int attempt, final String detail) {
        return new StatusChange(StatusChange.WORKER, bulkRef(initiating), hearingId, fromStatus, "NOT_ELIGIBLE", step,
                attempt, null, FinalOutcome.PERMISSION_WITHDRAWN.failureCode(), detail);
    }

    private static BulkRef bulkRef(final PipelineRow row) {
        return new BulkRef(row.ref().bulkId(), row.batch().logRef());
    }

    /** A row of the batch as read under the sweep's lock. */
    private record LockedRow(UUID hearingId, int rowVersion, String status, String step, boolean unpassed,
                             UUID claimToken, boolean live, int attempt) {

        /** The initiating row: still this worker's claim, at the version read at claim, as judged, before its deadline. */
        private boolean isStillClaimedAsJudged(final PipelineRow row) {
            return hearingId.equals(row.ref().hearingId()) && row.claimToken().equals(claimToken)
                    && rowVersion == row.rowVersion() && IN_PROGRESS.equals(status)
                    && Objects.equals(step, row.step() == null ? null : row.step().name()) && live;
        }

        /** Re-filtered under the lock: a row parked or moved meanwhile is left. */
        private boolean notYetPastRecheck() {
            return unpassed && ("PENDING".equals(status) || IN_PROGRESS.equals(status));
        }
    }

    /** Two parameters that may be null, which {@link Map#of} does not hold. */
    private static Map<String, Object> nullable(final String firstName, final Object first, final String secondName,
                                                final Object second) {
        final Map<String, Object> params = new HashMap<>();
        params.put(firstName, first);
        params.put(secondName, second);
        return params;
    }

    @Override
    public boolean recordRead(final PipelineRow row, final int versionRead, final ReadTargets targets) {
        return underClaim(row, false, bounds -> jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET step = 'READ', version_read = :versionRead, read_targets = CAST(:targets AS jsonb),
                               recheck_passed_at = COALESCE(recheck_passed_at, now()),
                               attempts = 0, step_started_at = NULL, failure_detail = NULL,
                               next_attempt_at = now(), updated_at = now(),
                        """ + RELEASE_CLAIM + FENCE)
                .param("versionRead", versionRead)
                .param("targets", targetsJson(targets))
                .params(fenceParams(row, row.rowVersion()))
                .update() == 1);
    }

    @Override
    public boolean backOff(final PipelineRow row, final Duration delay, final Duration budget, final String detail,
                           final boolean recheckPassed) {
        return underClaim(row, false, bounds -> jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET attempts = attempts + 1, failure_detail = :detail,
                               step_started_at = COALESCE(step_started_at, now()),
                               recheck_passed_at = CASE WHEN :passed THEN COALESCE(recheck_passed_at, now())
                                                        ELSE recheck_passed_at END,
                               next_attempt_at = LEAST(now() + :delayMillis * interval '1 millisecond',
                                                       COALESCE(step_started_at, now())
                                                           + :budgetMillis * interval '1 millisecond'),
                        """ + RELEASE_CLAIM + FENCE)
                .param(DETAIL, detail)
                .param("passed", recheckPassed)
                .param("delayMillis", delay.toMillis())
                .param(BUDGET, budget.toMillis())
                .params(fenceParams(row, row.rowVersion()))
                .update() == 1);
    }

    /** {@code read_targets}: ids only, in hearing's order (data-model.md). */
    private static String targetsJson(final ReadTargets targets) {
        return MAPPER.writeValueAsString(targets.cases().stream().map(caseTargets -> {
            final Map<String, Object> caseJson = new LinkedHashMap<>();
            caseJson.put("caseId", caseTargets.caseId());
            caseJson.put("defendants", caseTargets.defendants().stream().map(defendant -> {
                final Map<String, Object> defendantJson = new LinkedHashMap<>();
                defendantJson.put("defendantId", defendant.defendantId());
                defendantJson.put("masterDefendantId", defendant.masterDefendantId());
                defendantJson.put("offenceIds", defendant.offenceIds());
                return defendantJson;
            }).toList());
            return caseJson;
        }).toList());
    }

    /**
     * Runs work under a claim in one transaction bounded from the claim's processing deadline; when
     * the monotonic clock leaves no time for a statement, the transaction is rolled back and the lost
     * answer returned, as for a lost compare-and-set: nothing was written.
     */
    private <T> T underClaim(final PipelineRow row, final T lost, final Function<Bounds, T> work) {
        T result;
        try {
            result = transactions.execute(status -> work.apply(new Bounds(row)));
        } catch (final OutOfTimeException outOfTime) {
            LOGGER.info("Pipeline write not made: batch={}, hearing={}, the processing deadline left no time;"
                    + " the transaction was rolled back", row.batch().logRef(), row.ref().hearingId());
            result = lost;
        }
        return result;
    }

    /** The points of a transaction under a claim at which a test may pause the worker (004 plan, Testing: FaultIT). */
    public enum PausePoint {
        /** Just after a statement's {@code set_config} of {@code lock_timeout} and {@code statement_timeout}. */
        AFTER_SET_CONFIG,
        /** Just after the fenced compare-and-set, before the next statement. */
        AFTER_COMPARE_AND_SET
    }

    /**
     * A test-only pause point: does nothing here, and nothing in the service overrides it. A fault
     * suite's subclass of the store overrides it to stall the worker inside its transaction, so the
     * idle limit can be shown to end the session with nothing written (004 plan, Transaction bounds).
     * It is given the point only: no identifier, name or value.
     *
     * @param point where the transaction is
     */
    protected void pauseAt(final PausePoint point) {
        // No pause in the service: only a fault suite's subclass stalls here.
    }

    private <T> T inTransaction(final Supplier<T> work) {
        return transactions.execute(status -> {
            bound();
            return work.get();
        });
    }

    private void bound() {
        jdbcClient.sql("""
                        SELECT set_config('idle_in_transaction_session_timeout', :idle, true),
                               set_config('lock_timeout', :reserve, true),
                               set_config('statement_timeout', :reserve, true)""")
                .param("idle", settings.idleLimit().toMillis() + "ms")
                .param("reserve", settings.writeReserve().toMillis() + "ms")
                .query((rs, rowNum) -> rowNum)
                .list();
    }

    private static Map<String, Object> fenceParams(final PipelineRow row, final int version) {
        return Map.of(BULK_ID, row.ref().bulkId(), HEARING_ID, row.ref().hearingId(), VERSION, version,
                TOKEN, row.claimToken());
    }

    /**
     * The bounds of one transaction under a claim (004 plan, Transaction bounds): set at its start
     * with the idle limit, then before each statement the monotonic check and the allowance from D.
     */
    private final class Bounds {

        private final PipelineRow row;
        private boolean afterCas;

        private Bounds(final PipelineRow row) {
            this.row = row;
            allow(true);
        }

        /** Before each further statement. */
        private void next() {
            allow(false);
        }

        /** The fenced compare-and-set has been made: later statements run to D plus the write reserve. */
        private void casMade() {
            afterCas = true;
            pauseAt(PausePoint.AFTER_COMPARE_AND_SET);
        }

        private void allow(final boolean start) {
            final long reserve = settings.writeReserve().toNanos();
            final long limit = afterCas ? row.deadlineNanos() + reserve : row.deadlineNanos() - reserve;
            if (System.nanoTime() - limit >= 0) {
                throw new OutOfTimeException();
            }
            final String idle = start ? "set_config('idle_in_transaction_session_timeout', :idle, true), " : "";
            JdbcClient.StatementSpec statement = jdbcClient.sql("SELECT " + idle
                    + "set_config('lock_timeout', allowed, true), set_config('statement_timeout', allowed, true)"
                    + " FROM " + ALLOWANCE);
            if (start) {
                statement = statement.param("idle", settings.idleLimit().toMillis() + "ms");
            }
            statement.param("deadline", row.claimDeadlineAt())
                    .param("offsetMillis", (afterCas ? 1 : -1) * settings.writeReserve().toMillis())
                    .query((rs, rowNum) -> rowNum)
                    .list();
            pauseAt(PausePoint.AFTER_SET_CONFIG);
        }
    }

    /** No time left on the worker's monotonic clock for the next statement: the transaction rolls back. */
    private static final class OutOfTimeException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private OutOfTimeException() {
            super("The processing deadline left no time for the statement", null, false, false);
        }
    }
}

package uk.gov.hmcts.cp.bulkresulting.events.persistence;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.batch.OutcomeRollup;
import uk.gov.hmcts.cp.bulkresulting.batch.ReadTargetsJson;
import uk.gov.hmcts.cp.bulkresulting.events.Decision;
import uk.gov.hmcts.cp.bulkresulting.events.HearingRowState;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEvent;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEventKey;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeBatchFacts;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeEventName;
import uk.gov.hmcts.cp.bulkresulting.events.PayloadFields;
import uk.gov.hmcts.cp.bulkresulting.events.SharedReadClaim;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpTerminationPoints;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeTransactions;
import uk.gov.hmcts.cp.bulkresulting.events.port.TerminationPoints;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.StatusChange;

/**
 * One application in one transaction (005 data-model, Effects of a change): the kept event is
 * locked first ({@code FOR UPDATE SKIP LOCKED}, so another application of it is skipped, not waited
 * for), the row read and judged, the row written by compare-and-set (a confirmed save then writing
 * bulk's draft-ownership record; a final status from a rejection or a share success, and a late
 * success, and SHARED_ELSEWHERE from the STATE "207" read, with the batch locked first, the slot freed
 * and the batch rolled up; a park with the slot freed) and the event's state recorded. A lost
 * compare-and-set rolls the transaction back. A STATE "207" needing the day's shared results is claimed
 * in its own short transaction and recorded, once read, only while the event still holds that claim.
 * Each application that commits is logged once after its commit, with the event, batch (the
 * {@code batchRef} where the bulkId is withheld), hearing, step, attempt, command reference, statuses,
 * failure code and hearing's mapped error type and code in the MDC (FR-010, FR-025): at WARN when the
 * event ends ERROR, otherwise at INFO.
 */
public class JdbcOutcomeTransactions implements OutcomeTransactions {

    private static final Logger LOGGER = LoggerFactory.getLogger(JdbcOutcomeTransactions.class);
    private static final String EVENT_ID = "eventId";
    private static final String EVENT_NAME = "eventName";
    private static final String BULK_ID = "bulkId";
    private static final String HEARING_ID = "hearingId";
    private static final String APPLIED = "APPLIED";
    private static final String CHANGED = "CHANGED";
    private static final String DETAIL = "detail";
    private static final String VERSION = "version";
    private static final String UNCONFIRMED = "UNCONFIRMED";
    /** The writer 007's hooks name for this feature's changes. */
    private static final String WRITER = "event";
    private static final String APPLIED_LINE = "Kept event applied: event={}, reason={}";
    private static final String WAITING_LINE = "Kept event waiting: event={}, reason={}";
    private static final String SUCCESS = "SUCCESS";
    private static final String SHARED_BY = "sharedBy";
    private static final String SHARED_ON = "sharedOn";
    /** A share success: bulk shared as the submitter, when it received the success (the kept event's receipt). */
    private static final String SHARED_BY_THE_SUBMITTER = """
            shared_by = CAST(:sharedBy AS uuid),
            shared_at = (SELECT received_at FROM bulk_event_inbox
                          WHERE event_id = :eventId AND event_name = :eventName),
            """;
    /** A STATE "207" read's SUCCESS: the submitter, and the start of this batch's shared day, Europe/London. */
    private static final String SUCCESS_AS_READ = """
            shared_by = CAST(:sharedBy AS uuid),
            shared_at = CAST(:sharedOn AS date)::timestamp AT TIME ZONE 'Europe/London',
            """;
    /** A STATE "207" read's SHARED_ELSEWHERE: the sharer it showed and the start of the shared day, Europe/London. */
    private static final String SHARED_AS_READ = """
            shared_by = CAST(:sharedBy AS uuid),
            shared_at = CAST(:sharedOn AS date)::timestamp AT TIME ZONE 'Europe/London',
            """;
    /**
     * The 207 read claim on the kept event: only an event RECEIVED and due, whose row still needs the
     * read (rule 8: open, and not parked ALL_TARGETS_SHARED_PENDING; written null-safe for an expired
     * wait's NULL failure code). The row is read, not locked: a share success not yet committed costs at
     * most one read the recording then judges unneeded.
     */
    private static final String CLAIM_FOR_READ = """
            WITH claimed AS (
                UPDATE bulk_event_inbox
                   SET read_claim_token = :token, reason = 'READ_CLAIMED',
                       next_apply_at = now() + :claimMillis * interval '1 millisecond'
                 WHERE event_id = :eventId AND event_name = :eventName AND state = 'RECEIVED'
                   AND next_apply_at <= now()
                   AND EXISTS (SELECT 1 FROM bulk_resulting_hearing h
                               WHERE h.bulk_id = bulk_event_inbox.bulk_id
                                 AND h.hearing_id = bulk_event_inbox.hearing_id
                                 AND h.status IN (:open)
                                 AND NOT (h.status = 'UNCONFIRMED'
                                          AND h.failure_code IS NOT DISTINCT FROM 'ALL_TARGETS_SHARED_PENDING'))
                RETURNING bulk_id, hearing_id)
            SELECT c.hearing_id, b.hearing_date, b.created_by
            FROM claimed c JOIN bulk_resulting b ON b.bulk_id = c.bulk_id""";

    private final JdbcClient jdbcClient;
    private final TransactionTemplate transactions;
    private final Duration sweepInterval;
    private final Duration readClaim;
    private final TransientLockRetry.Bounds bounds;
    private final TransientLockRetry retry;
    private final OutcomeEventObserver observer;
    private final Clock clock;
    private final OutcomeRollup rollup;
    private final TerminationPoints terminationPoints;

    /**
     * Creates the adapter, with no termination points.
     *
     * @param jdbcClient    the JDBC client
     * @param transactions  the transactions
     * @param sweepInterval how far a waiting event's next application moves on
     * @param readClaim     how long a claim for the STATE "207" read holds the event
     * @param observer      the telemetry hook, told of each confirmation in its transaction
     * @param clock         the clock a confirmation's time since its step started is measured on
     * @param rollup        004's slot release and batch roll-up, in the applying transaction
     */
    public JdbcOutcomeTransactions(final JdbcClient jdbcClient, final TransactionTemplate transactions,
                                   final Duration sweepInterval, final Duration readClaim,
                                   final OutcomeEventObserver observer, final Clock clock, final OutcomeRollup rollup) {
        this(jdbcClient, transactions, new Timings(sweepInterval, readClaim), observer, clock, rollup,
                new NoOpTerminationPoints());
    }

    /**
     * Creates the adapter.
     *
     * @param jdbcClient        the JDBC client
     * @param transactions      the transactions
     * @param timings           the sweep interval and the read claim
     * @param observer          the telemetry hook, told of each confirmation in its transaction
     * @param clock             the clock a confirmation's time since its step started is measured on
     * @param rollup            004's slot release and batch roll-up, in the applying transaction
     * @param terminationPoints told as an application reaches its named points
     */
    public JdbcOutcomeTransactions(final JdbcClient jdbcClient, final TransactionTemplate transactions,
                                   final Timings timings, final OutcomeEventObserver observer, final Clock clock,
                                   final OutcomeRollup rollup, final TerminationPoints terminationPoints) {
        this(jdbcClient, transactions, timings, observer, clock, rollup, terminationPoints,
                new TransientLockRetry(TransientLockRetry.JITTERED));
    }

    /**
     * Creates the adapter with a given retry (its pause, for tests).
     *
     * @param jdbcClient        the JDBC client
     * @param transactions      the transactions
     * @param timings           the sweep interval, the read claim and the transaction bounds
     * @param observer          the telemetry hook, told of each confirmation in its transaction
     * @param clock             the clock a confirmation's time since its step started is measured on
     * @param rollup            004's slot release and batch roll-up, in the applying transaction
     * @param terminationPoints told as an application reaches its named points
     * @param retry             runs a transaction again when it lost a lock
     */
    @SuppressWarnings("checkstyle:ParameterNumber")
    public JdbcOutcomeTransactions(final JdbcClient jdbcClient, final TransactionTemplate transactions,
                                   final Timings timings, final OutcomeEventObserver observer, final Clock clock,
                                   final OutcomeRollup rollup, final TerminationPoints terminationPoints,
                                   final TransientLockRetry retry) {
        this.jdbcClient = jdbcClient;
        this.transactions = transactions;
        this.sweepInterval = timings.sweepInterval();
        this.readClaim = timings.readClaim();
        this.bounds = timings.bounds();
        this.retry = retry;
        this.observer = observer;
        this.clock = clock;
        this.rollup = rollup;
        this.terminationPoints = terminationPoints;
    }

    /**
     * The application's timings.
     *
     * @param sweepInterval how far a waiting event's next application moves on
     * @param readClaim     how long a claim for the STATE "207" read holds the event
     * @param bounds        each applying transaction's {@code lock_timeout} and idle-in-transaction timeout
     */
    public record Timings(Duration sweepInterval, Duration readClaim, TransientLockRetry.Bounds bounds) {

        /**
         * Timings with the default transaction bounds.
         *
         * @param sweepInterval how far a waiting event's next application moves on
         * @param readClaim     how long a claim for the STATE "207" read holds the event
         */
        public Timings(final Duration sweepInterval, final Duration readClaim) {
            this(sweepInterval, readClaim, TransientLockRetry.Bounds.DEFAULTS);
        }
    }

    @Override
    public Result applyOnce(final KeptEventKey key, final BiFunction<KeptEvent, HearingRowState, Decision> judge) {
        return apply(key, Optional.empty(), judge);
    }

    /**
     * The claim (005 plan.md, STATE "207"): only an event still RECEIVED and due is taken (no live claim,
     * and no back-off or wait another application set), and only while its row still needs the read (not
     * final and not parked ALL_TARGETS_SHARED_PENDING, rule 8), as the row may have settled since judging; it is left RECEIVED {@code READ_CLAIMED} with a new token and not due until the claim
     * expires, so neither the sweep nor another instance reads meanwhile, and an instance that stops
     * during the read leaves the claim to expire. The inner join to the batch finds its row: a claim
     * follows only an {@code applyOnce} that read the hearing row joined to that batch ({@code single()},
     * which throws when the batch is missing), and nothing deletes a batch row (the purge of old batch
     * data is a later increment).
     */
    @Override
    public Optional<SharedReadClaim> claimForRead(final KeptEventKey key) {
        final UUID token = UUID.randomUUID();
        return inTransaction(status -> jdbcClient.sql(CLAIM_FOR_READ)
                .param("token", token)
                .param("open", HearingRowState.OPEN)
                .param("claimMillis", readClaim.toMillis())
                .param(EVENT_ID, key.eventId())
                .param(EVENT_NAME, key.eventName())
                .query((rs, rowNum) -> new SharedReadClaim(token, rs.getObject("hearing_id", UUID.class),
                        rs.getObject("hearing_date", LocalDate.class), rs.getObject("created_by", UUID.class)))
                .optional());
    }

    @Override
    public Result recordWithAnswer(final KeptEventKey key, final UUID token,
                                   final BiFunction<KeptEvent, HearingRowState, Decision> judge) {
        final Result result = apply(key, Optional.of(token), judge);
        if (result == Result.NEEDS_READ) {
            throw new IllegalStateException("A STATE 207 judged with the read's answer needed another read");
        }
        return result;
    }

    private Result apply(final KeptEventKey key, final Optional<UUID> claimToken,
                         final BiFunction<KeptEvent, HearingRowState, Decision> judge) {
        final Applied applied = inTransaction(status -> {
            final Optional<KeptEvent> event = lockEvent(key, claimToken);
            Applied attempt = new Applied(Result.SKIPPED, null);
            if (event.isPresent()) {
                final HearingRowState row = readRow(event.get().correlationId());
                if (claimToken.isPresent()) {
                    terminationPoints.reached(TerminationPoints.Point.BEFORE_RECORDING_COMPARE_AND_SET);
                }
                final Decision decision = judge.apply(event.get(), row);
                final Result result = recordDecision(key, decision, event.get(), row);
                attempt = new Applied(result, null);
                if (result == Result.LOST) {
                    status.setRollbackOnly();
                } else if (result == Result.DONE) {
                    attempt = new Applied(result, logLine(decision, event.get(), row));
                    terminationPoints.reached(claimToken.isPresent() ? TerminationPoints.Point.AFTER_SHARED_READ
                            : TerminationPoints.Point.DURING_APPLICATION);
                }
            }
            return attempt;
        });
        if (applied.result() == Result.DONE) {
            applied.line().writeTo(LOGGER);
            terminationPoints.reached(TerminationPoints.Point.AFTER_APPLICATION_COMMIT);
        }
        return applied.result();
    }

    /**
     * One applying transaction, its {@code lock_timeout} and idle-in-transaction timeout set first, run again by {@link TransientLockRetry}
     * when it lost a lock. Each try builds its answer afresh; only the committed try's answer is returned,
     * and what reports a committed outcome (the log line, {@code AFTER_APPLICATION_COMMIT}) runs after it.
     */
    private <T> T inTransaction(final TransactionCallback<T> work) {
        return retry.run(() -> transactions.execute(status -> {
            TransientLockRetry.bound(jdbcClient, bounds);
            return work.doInTransaction(status);
        }));
    }

    /** A try's answer: its result and, when it applied the event, its line. */
    private record Applied(Result result, OutcomeLogLine line) {
    }

    /**
     * The line of an application that committed: the row's status before and after, the failure code
     * written and, for a mapped pair only, hearing's error type and code (FR-025).
     */
    // Every decision is named so a new one fails to compile; some need nothing of their own for the line.
    @SuppressWarnings("PMD.UnusedLocalVariable")
    private static OutcomeLogLine logLine(final Decision decision, final KeptEvent event, final HearingRowState row) {
        final CorrelationId id = event.correlationId();
        final String eventName = event.name().wireName();
        final OutcomeLogLine line = OutcomeLogLine.about(event.eventId(), eventName)
                .command(id, new OutcomeLogLine.RowFacts(row.batch().batchRef(), row.status(), row.readTargets()))
                .hearingError(event.name(), id, event.payload().errorType(), event.payload().errorCode());
        final String unchanged = row.status();
        final String confirmed = UNCONFIRMED.equals(unchanged) ? "IN_PROGRESS" : unchanged;
        return switch (decision) {
            case Decision.Error error -> line.statuses(unchanged, unchanged)
                    .warn(OutcomeLogLine.IN_ERROR, eventName, error.reason());
            case Decision.NoChange noChange -> line.statuses(unchanged, unchanged)
                    .info(APPLIED_LINE, eventName, noChange.reason());
            case Decision.Wait wait -> line.statuses(unchanged, unchanged).info(WAITING_LINE, eventName, wait.reason());
            case Decision.RecordOwnership ownership -> line.statuses(unchanged, unchanged)
                    .info(APPLIED_LINE, eventName, ownership.reason());
            case Decision.ConfirmAttendance confirm -> line.statuses(unchanged, confirmed)
                    .info(APPLIED_LINE, eventName, CHANGED);
            case Decision.ConfirmSave confirm -> line.statuses(unchanged, confirmed)
                    .info(APPLIED_LINE, eventName, CHANGED);
            case Decision.Settle settle -> line.statuses(unchanged, settle.status()).failureCode(settle.failureCode())
                    .info(APPLIED_LINE, eventName, CHANGED);
            case Decision.Park park -> line.statuses(unchanged, UNCONFIRMED).failureCode(park.failureCode())
                    .info(APPLIED_LINE, eventName, CHANGED);
            case Decision.LateSuccess late -> line.statuses(unchanged, "SUCCESS")
                    .info(APPLIED_LINE, eventName, CHANGED);
            case Decision.SharedElsewhere shared -> line.statuses(unchanged, "SHARED_ELSEWHERE")
                    .info(APPLIED_LINE, eventName, CHANGED);
            case Decision.NeedsSharedRead needsRead ->
                    throw new IllegalStateException("A needed read is not an application that committed");
        };
    }

    /**
     * The kept event, RECEIVED and due (its back-off, wait or another application's read claim over) or,
     * when recording a read's answer, still held by that claim, whether or not its deadline has passed.
     */
    private Optional<KeptEvent> lockEvent(final KeptEventKey key, final Optional<UUID> claimToken) {
        return jdbcClient.sql("""
                        SELECT event_id, event_name, correlation_id, payload_hearing_id, payload_defendant_id,
                               payload_hearing_day, error_type, error_code, last_updated_version
                        FROM bulk_event_inbox
                        WHERE event_id = :eventId AND event_name = :eventName AND state = 'RECEIVED'
                          AND ((CAST(:token AS uuid) IS NULL AND next_apply_at <= now())
                               OR read_claim_token = CAST(:token AS uuid))
                        FOR UPDATE SKIP LOCKED""")
                .param(EVENT_ID, key.eventId())
                .param(EVENT_NAME, key.eventName())
                .param("token", claimToken.orElse(null))
                .query((rs, rowNum) -> keptEvent(rs))
                .optional();
    }

    private static KeptEvent keptEvent(final ResultSet rs) throws SQLException {
        final String name = rs.getString("event_name");
        final String correlation = rs.getString("correlation_id");
        return new KeptEvent(rs.getObject("event_id", UUID.class),
                OutcomeEventName.fromWireName(name).orElseThrow(() -> new IllegalStateException(
                        "A kept event has a name outside the six")),
                CorrelationId.parse(correlation).orElseThrow(() -> new IllegalStateException(
                        "A kept event has a correlation id not in the bulk format")),
                new PayloadFields(false, rs.getObject("payload_hearing_id", UUID.class),
                        rs.getObject("payload_defendant_id", UUID.class),
                        rs.getObject("payload_hearing_day", LocalDate.class), rs.getString("error_type"),
                        rs.getString("error_code"), (Integer) rs.getObject("last_updated_version"), null));
    }

    private HearingRowState readRow(final CorrelationId id) {
        return jdbcClient.sql("""
                        SELECT h.status, h.failure_code, h.step, h.attempt, h.pending_defendant_id,
                               h.confirmed_defendant_ids, h.command_correlation_id, h.repeat_used_correlation_id,
                               h.read_targets::text AS read_targets, h.row_version, h.share_correlation_ids,
                               h.version_read, h.inflight_slot, h.step_started_at, h.first_unconfirmed_at,
                               b.created_by, b.hearing_date, b.status AS batch_status,
                               CASE WHEN jsonb_typeof(b.template) = 'array' THEN jsonb_array_length(b.template) END
                                   AS template_lines, b.batch_ref
                        FROM bulk_resulting_hearing h JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                        WHERE h.bulk_id = :bulkId AND h.hearing_id = :hearingId""")
                .param(BULK_ID, id.bulkId())
                .param(HEARING_ID, id.hearingId())
                .query((rs, rowNum) -> rowState(id, rs))
                .single();
    }

    /**
     * The row as the application judges it. A batch whose stored template is not a JSON array (changed after
     * the claim, by a data fix or a restore) has no line count: the application fails, never judged, and the
     * batch is named once in one ERROR line by its reference and the column; no other row is affected.
     */
    private static HearingRowState rowState(final CorrelationId id, final ResultSet rs) throws SQLException {
        final Integer templateLines = rs.getObject("template_lines", Integer.class);
        if (templateLines == null) {
            final UUID batchRef = rs.getObject("batch_ref", UUID.class);
            LOGGER.error("Kept event not applied: the stored batch template is not a JSON array: batch={}, "
                    + "column=bulk_resulting.template", batchRef == null ? id.bulkId() : batchRef);
            throw new IllegalStateException("The stored batch template is not a JSON array");
        }
        final String step = rs.getString("step");
        final Array confirmed = rs.getArray("confirmed_defendant_ids");
        final Array shareIds = rs.getArray("share_correlation_ids");
        return new HearingRowState(rs.getString("status"), rs.getString("failure_code"),
                step == null ? null : Step.valueOf(step), rs.getInt("attempt"),
                rs.getObject("pending_defendant_id", UUID.class),
                confirmed == null ? List.of() : Arrays.asList((UUID[]) confirmed.getArray()),
                rs.getString("command_correlation_id"), rs.getString("repeat_used_correlation_id"),
                readTargets(rs.getString("read_targets")), rs.getInt("row_version"),
                shareIds == null ? List.of() : Arrays.asList((String[]) shareIds.getArray()),
                rs.getObject("version_read", Integer.class), rs.getObject("inflight_slot", Integer.class),
                rs.getObject("step_started_at", OffsetDateTime.class),
                rs.getObject("first_unconfirmed_at", OffsetDateTime.class),
                new OutcomeBatchFacts(rs.getObject("created_by", UUID.class),
                        rs.getObject("hearing_date", LocalDate.class), rs.getString("batch_status"),
                        templateLines, rs.getObject("batch_ref", UUID.class)));
    }

    private static ReadTargets readTargets(final String json) {
        return json == null ? null : ReadTargetsJson.parse(json);
    }

    // Every decision is named so a new one fails to compile; a needed read writes nothing, so its version is unused.
    @SuppressWarnings("PMD.UnusedLocalVariable")
    private Result recordDecision(final KeptEventKey key, final Decision decision, final KeptEvent event,
                          final HearingRowState row) {
        return switch (decision) {
            case Decision.Error error -> {
                mark(key, "ERROR", error.reason());
                yield Result.DONE;
            }
            case Decision.NoChange noChange -> {
                mark(key, APPLIED, noChange.reason());
                yield Result.DONE;
            }
            case Decision.Wait wait -> {
                jdbcClient.sql("""
                                UPDATE bulk_event_inbox
                                   SET reason = :reason, next_apply_at = now() + :sweepMillis * interval '1 millisecond',
                                       read_claim_token = NULL
                                 WHERE event_id = :eventId AND event_name = :eventName""")
                        .param("reason", wait.reason())
                        .param("sweepMillis", sweepInterval.toMillis())
                        .param(EVENT_ID, key.eventId())
                        .param(EVENT_NAME, key.eventName())
                        .update();
                yield Result.DONE;
            }
            case Decision.ConfirmAttendance confirm -> confirmAttendance(key, confirm, event.correlationId(), row);
            case Decision.ConfirmSave confirm -> confirmSave(key, confirm, event.correlationId(), row);
            case Decision.RecordOwnership ownership -> recordOwnership(key, ownership, event.correlationId());
            case Decision.Settle settle -> settle(key, settle, event.correlationId(), row);
            case Decision.Park park -> park(key, park, event.correlationId(), row);
            case Decision.LateSuccess late -> lateSuccess(key, late, event.correlationId(), row);
            case Decision.NeedsSharedRead needsRead -> Result.NEEDS_READ;
            case Decision.SharedElsewhere shared -> sharedElsewhere(key, shared, event.correlationId(), row);
        };
    }

    /**
     * A final status from a rejection, or SUCCESS (FR-012, FR-016, FR-022, FR-023): the batch locked, then the
     * row's slot, then the row's compare-and-set (claim and due time cleared, the record of the commands sent
     * kept; a SUCCESS records who shared the hearing and when: from a share success, the batch's submitter and
     * the kept event's receipt; from a STATE "207" read, the submitter and the start of this batch's shared
     * day), then the slot freed by 004's predicate and the batch rolled up by 004's rule, all in this
     * transaction; the observer told in it.
     */
    private Result settle(final KeptEventKey key, final Decision.Settle settle, final CorrelationId id,
                          final HearingRowState row) {
        final boolean heldSlot = rollup.lockBatchAndSlot(id.bulkId(), id.hearingId());
        final boolean success = SUCCESS.equals(settle.status());
        final Decision.ReadShare read = settle.readShare();
        String sharer = "";
        if (success) {
            sharer = read == null ? SHARED_BY_THE_SUBMITTER : SUCCESS_AS_READ;
        }
        JdbcClient.StatementSpec update = jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET status = :status, failure_code = :code, failure_detail = :detail,
                        """ + sharer + """
                               claim_owner = NULL, claim_token = NULL, claim_expires_at = NULL,
                               claim_deadline_at = NULL, next_attempt_at = NULL, inflight_slot = NULL,
                               row_version = row_version + 1, updated_at = now()
                         WHERE bulk_id = :bulkId AND hearing_id = :hearingId AND row_version = :version""")
                .param("status", settle.status())
                .param("code", settle.failureCode())
                .param(DETAIL, settle.failureDetail())
                .param(BULK_ID, id.bulkId())
                .param(HEARING_ID, id.hearingId())
                .param(VERSION, settle.rowVersion());
        if (success && read == null) {
            update = sharedBySubmitter(update, key, row);
        } else if (success) {
            update = update.param(SHARED_BY, row.batch().createdBy()).param(SHARED_ON, read.sharedOn());
        }
        final boolean changed = update.update() == 1;
        Result result = Result.LOST;
        if (changed) {
            observer.finalChange(change(id, row, settle.status(), settle.failureCode(), settle.failureDetail()),
                    settle.errorType(), settle.errorCode());
            rollup.freeSlotAndRollUp(id.bulkId(), id.hearingId(), heldSlot);
            mark(key, APPLIED, CHANGED);
            result = Result.DONE;
        }
        return result;
    }

    /**
     * SHARED_ELSEWHERE from the STATE "207" read (rule 8, FR-018), as a final change: the batch locked, then
     * the row's slot, then the row's compare-and-set (the sharer and the start of the shared day,
     * Europe/London, as 004 writes them; failure, claim and due time cleared; the record of the commands
     * sent and the UNCONFIRMED times kept), then the slot freed and the batch rolled up; the observer told
     * in the transaction.
     */
    private Result sharedElsewhere(final KeptEventKey key, final Decision.SharedElsewhere shared,
                                   final CorrelationId id, final HearingRowState row) {
        final boolean heldSlot = rollup.lockBatchAndSlot(id.bulkId(), id.hearingId());
        final boolean changed = jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET status = 'SHARED_ELSEWHERE', failure_code = NULL, failure_detail = NULL,
                        """ + SHARED_AS_READ + """
                               claim_owner = NULL, claim_token = NULL, claim_expires_at = NULL,
                               claim_deadline_at = NULL, next_attempt_at = NULL, inflight_slot = NULL,
                               row_version = row_version + 1, updated_at = now()
                         WHERE bulk_id = :bulkId AND hearing_id = :hearingId AND row_version = :version""")
                .param(SHARED_BY, shared.sharedBy())
                .param(SHARED_ON, shared.sharedOn())
                .param(BULK_ID, id.bulkId())
                .param(HEARING_ID, id.hearingId())
                .param(VERSION, shared.rowVersion())
                .update() == 1;
        Result result = Result.LOST;
        if (changed) {
            observer.finalChange(change(id, row, "SHARED_ELSEWHERE", null, null), null, null);
            rollup.freeSlotAndRollUp(id.bulkId(), id.hearingId(), heldSlot);
            mark(key, APPLIED, CHANGED);
            result = Result.DONE;
        }
        return result;
    }

    /**
     * A late success (rule 7, FR-016, FR-023): the batch locked, then the row's slot if it holds one, then
     * the row's compare-and-set to SUCCESS whatever its status (the submitter as the sharer and the kept
     * event's receipt as the shared time, replacing a SHARED_ELSEWHERE row's; failure, claim and due time
     * cleared; the record of the commands sent and the UNCONFIRMED times kept), then the slot freed by
     * 004's predicate
     * and the batch rolled up again by 004's rule, even when it is already COMPLETED, PARTIAL or FAILED;
     * the observer told of the late success in the transaction.
     */
    private Result lateSuccess(final KeptEventKey key, final Decision.LateSuccess late, final CorrelationId id,
                               final HearingRowState row) {
        final boolean heldSlot = rollup.lockBatchAndSlot(id.bulkId(), id.hearingId());
        final boolean changed = sharedBySubmitter(jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET status = 'SUCCESS', failure_code = NULL, failure_detail = NULL,
                        """ + SHARED_BY_THE_SUBMITTER + """
                               claim_owner = NULL, claim_token = NULL, claim_expires_at = NULL,
                               claim_deadline_at = NULL, next_attempt_at = NULL, inflight_slot = NULL,
                               row_version = row_version + 1, updated_at = now()
                         WHERE bulk_id = :bulkId AND hearing_id = :hearingId AND row_version = :version""")
                .param(BULK_ID, id.bulkId())
                .param(HEARING_ID, id.hearingId())
                .param(VERSION, late.rowVersion()), key, row)
                .update() == 1;
        Result result = Result.LOST;
        if (changed) {
            observer.lateSuccess(change(id, row, "SUCCESS", null, null));
            rollup.freeSlotAndRollUp(id.bulkId(), id.hearingId(), heldSlot);
            mark(key, APPLIED, CHANGED);
            result = Result.DONE;
        }
        return result;
    }

    /** The parameters of {@link #SHARED_BY_THE_SUBMITTER}: the batch's submitter and the kept event's key. */
    private static JdbcClient.StatementSpec sharedBySubmitter(final JdbcClient.StatementSpec update,
                                                              final KeptEventKey key, final HearingRowState row) {
        return update.param(SHARED_BY, row.batch().createdBy())
                .param(EVENT_ID, key.eventId())
                .param(EVENT_NAME, key.eventName());
    }

    /**
     * A park (FR-015, FR-022): the row's slot locked, then the row's compare-and-set to UNCONFIRMED with
     * the park code, its step kept, claim and due time cleared, its first UNCONFIRMED time set if unset and
     * its last set now; then the slot freed by 004's predicate. No roll-up: the row is still in flight.
     */
    private Result park(final KeptEventKey key, final Decision.Park park, final CorrelationId id,
                        final HearingRowState row) {
        final boolean heldSlot = rollup.lockSlot(id.bulkId(), id.hearingId());
        final boolean changed = jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET status = 'UNCONFIRMED', failure_code = :code, failure_detail = :detail,
                               claim_owner = NULL, claim_token = NULL, claim_expires_at = NULL,
                               claim_deadline_at = NULL, next_attempt_at = NULL, inflight_slot = NULL,
                               first_unconfirmed_at = COALESCE(first_unconfirmed_at, now()),
                               last_unconfirmed_at = now(),
                               row_version = row_version + 1, updated_at = now()
                         WHERE bulk_id = :bulkId AND hearing_id = :hearingId AND row_version = :version""")
                .param("code", park.failureCode())
                .param(DETAIL, park.failureDetail())
                .param(BULK_ID, id.bulkId())
                .param(HEARING_ID, id.hearingId())
                .param(VERSION, park.rowVersion())
                .update() == 1;
        Result result = Result.LOST;
        if (changed) {
            observer.parked(change(id, row, UNCONFIRMED, park.failureCode(), park.failureDetail()));
            rollup.freeSlot(id.bulkId(), id.hearingId(), heldSlot);
            mark(key, APPLIED, CHANGED);
            result = Result.DONE;
        }
        return result;
    }

    /** The change as the hooks receive it: identifiers and bounded values only (007 hook-calls.md). */
    private static StatusChange change(final CorrelationId id, final HearingRowState row, final String toStatus,
                                       final String failureCode, final String failureDetail) {
        final UUID logRef = row.batch().batchRef() == null ? id.bulkId() : row.batch().batchRef();
        return new StatusChange(WRITER, new BulkRef(id.bulkId(), logRef), id.hearingId(), row.status(), toStatus,
                row.step(), row.attempt(), null, failureCode, failureDetail);
    }

    /**
     * 004's row contract, "Save confirmed": one compare-and-set to DRAFT_SAVED, due now, the slot
     * untouched; then bulk's ownership of the draft is recorded (FR-013, FR-014), in the same
     * transaction and after the row (the lock order).
     */
    private Result confirmSave(final KeptEventKey key, final Decision.ConfirmSave confirm, final CorrelationId id,
                               final HearingRowState row) {
        final boolean changed = jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET step = 'DRAFT_SAVED', failure_code = NULL, failure_detail = NULL,
                               claim_owner = NULL, claim_token = NULL, claim_expires_at = NULL,
                               claim_deadline_at = NULL, attempts = 0, step_started_at = NULL,
                               next_attempt_at = now(),
                               status = CASE WHEN status = 'UNCONFIRMED' THEN 'IN_PROGRESS' ELSE status END,
                               row_version = row_version + 1, updated_at = now()
                         WHERE bulk_id = :bulkId AND hearing_id = :hearingId AND row_version = :version""")
                .param(BULK_ID, id.bulkId())
                .param(HEARING_ID, id.hearingId())
                .param(VERSION, confirm.rowVersion())
                .update() == 1;
        Result result = Result.LOST;
        if (changed) {
            upsertOwnership(id, confirm.versionWritten());
            observer.confirmationApplied(Step.DRAFT_SENT, sinceStepStarted(row));
            mark(key, APPLIED, CHANGED);
            result = Result.DONE;
        }
        return result;
    }

    /**
     * Rule 9 with no row change: the row is held {@code FOR SHARE} at the version judged, so a row
     * changed since (to SUCCESS, say) is judged again rather than recorded on, then the ownership record
     * is written and the event marked applied with the reason the row was left.
     */
    private Result recordOwnership(final KeptEventKey key, final Decision.RecordOwnership ownership,
                                   final CorrelationId id) {
        final boolean unchanged = jdbcClient.sql("""
                        SELECT row_version FROM bulk_resulting_hearing
                        WHERE bulk_id = :bulkId AND hearing_id = :hearingId AND row_version = :version
                        FOR SHARE""")
                .param(BULK_ID, id.bulkId())
                .param(HEARING_ID, id.hearingId())
                .param(VERSION, ownership.rowVersion())
                .query(Integer.class)
                .optional()
                .isPresent();
        Result result = Result.LOST;
        if (unchanged) {
            upsertOwnership(id, ownership.versionWritten());
            mark(key, APPLIED, ownership.reason());
            result = Result.DONE;
        }
        return result;
    }

    /** The draft-ownership record, never replacing one with a higher version (FR-014). */
    private void upsertOwnership(final CorrelationId id, final int versionWritten) {
        jdbcClient.sql("""
                        INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
                        VALUES (:hearingId, :hearingDay, :versionWritten, :bulkId)
                        ON CONFLICT (hearing_id, hearing_day) DO UPDATE
                           SET version_written = EXCLUDED.version_written, bulk_id = EXCLUDED.bulk_id
                         WHERE bulk_draft_owner.version_written <= EXCLUDED.version_written""")
                .param(HEARING_ID, id.hearingId())
                .param("hearingDay", id.hearingDay())
                .param("versionWritten", versionWritten)
                .param(BULK_ID, id.bulkId())
                .update();
    }

    private Duration sinceStepStarted(final HearingRowState row) {
        return row.stepStartedAt() == null ? null : Duration.between(row.stepStartedAt().toInstant(), clock.instant());
    }

    /** 004's row contract, "Attendance confirmed for D": one compare-and-set; the slot is untouched. */
    private Result confirmAttendance(final KeptEventKey key, final Decision.ConfirmAttendance confirm,
                                     final CorrelationId id, final HearingRowState row) {
        final boolean changed = jdbcClient.sql("""
                        UPDATE bulk_resulting_hearing
                           SET confirmed_defendant_ids = array_append(confirmed_defendant_ids, :defendantId),
                               pending_defendant_id = NULL, failure_code = NULL, failure_detail = NULL,
                               claim_owner = NULL, claim_token = NULL, claim_expires_at = NULL,
                               claim_deadline_at = NULL, attempts = 0, step_started_at = NULL,
                               next_attempt_at = now(),
                               status = CASE WHEN status = 'UNCONFIRMED' THEN 'IN_PROGRESS' ELSE status END,
                               row_version = row_version + 1, updated_at = now()
                         WHERE bulk_id = :bulkId AND hearing_id = :hearingId AND row_version = :version""")
                .param("defendantId", confirm.defendantId())
                .param(BULK_ID, id.bulkId())
                .param(HEARING_ID, id.hearingId())
                .param(VERSION, confirm.rowVersion())
                .update() == 1;
        Result result = Result.LOST;
        if (changed) {
            observer.confirmationApplied(Step.ATTENDANCE_SENT, sinceStepStarted(row));
            mark(key, APPLIED, CHANGED);
            result = Result.DONE;
        }
        return result;
    }

    private void mark(final KeptEventKey key, final String state, final String reason) {
        jdbcClient.sql("""
                        UPDATE bulk_event_inbox
                           SET state = :state, reason = :reason, applied_at = now(), read_claim_token = NULL
                         WHERE event_id = :eventId AND event_name = :eventName""")
                .param("state", state)
                .param("reason", reason)
                .param(EVENT_ID, key.eventId())
                .param(EVENT_NAME, key.eventName())
                .update();
    }
}

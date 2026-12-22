package uk.gov.hmcts.cp.bulkresulting.events.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import uk.gov.hmcts.cp.bulkresulting.batch.ReadTargetsJson;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEvent;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEventKey;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeEventName;
import uk.gov.hmcts.cp.bulkresulting.events.PayloadFields;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpTerminationPoints;
import uk.gov.hmcts.cp.bulkresulting.events.port.TerminationPoints;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;

/**
 * {@code bulk_event_inbox}. Stores only the ids, the correlation id's parts and the bounded payload
 * fields 005's data model names; never the payload, a name or free text (FR-008). An event that ends
 * ERROR, at receipt or at the limit of failed applications, is logged once at WARN once that is
 * committed, with its ids, its batch (the {@code batchRef} where the bulkId is withheld), hearing, step,
 * attempt and statuses in the MDC (FR-010, FR-025).
 */
public class JdbcKeptEventStore implements KeptEventStore {

    private static final Logger LOGGER = LoggerFactory.getLogger(JdbcKeptEventStore.class);
    private static final Pattern BOUNDED_CODE = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    private static final String EVENT_ID = "eventId";
    private static final String EVENT_NAME = "eventName";
    private static final String ERROR = "ERROR";
    private static final String FAILED_REPEATEDLY = "FAILED_REPEATEDLY";

    /**
     * Counts a failed application, fenced by the claim: with no token, only an event still due (as a
     * tokenless application locks only a due event, that is its own rolled-back failure or an expired claim,
     * never a live claim, nor a wait or back-off written since); with one, only the event still held by that
     * claim. Returns the counted state and the log line's facts.
     */
    private static final String COUNT_FAILURE = """
            WITH counted AS (
                UPDATE bulk_event_inbox
                   SET failure_count = failure_count + 1,
                       state = CASE WHEN failure_count + 1 >= :max THEN 'ERROR' ELSE 'RECEIVED' END,
                       reason = CASE WHEN failure_count + 1 >= :max THEN 'FAILED_REPEATEDLY'
                                     ELSE 'APPLY_FAILED' END,
                       applied_at = CASE WHEN failure_count + 1 >= :max THEN now() END,
                       read_claim_token = NULL,
                       next_apply_at = now() + :sweepMillis * interval '1 millisecond'
                 WHERE event_id = :eventId AND event_name = :eventName AND state = 'RECEIVED'
                   AND ((CAST(:token AS uuid) IS NULL AND next_apply_at <= now())
                        OR read_claim_token = CAST(:token AS uuid))
                RETURNING state, correlation_id, bulk_id, hearing_id, error_type, error_code)
            SELECT c.state, c.correlation_id, c.error_type, c.error_code, b.batch_ref, h.status,
                   h.read_targets::text AS read_targets
            FROM counted c
            LEFT JOIN bulk_resulting b ON b.bulk_id = c.bulk_id
            LEFT JOIN bulk_resulting_hearing h ON h.bulk_id = c.bulk_id AND h.hearing_id = c.hearing_id""";

    private final JdbcClient jdbcClient;
    private final TransactionTemplate transactions;
    private final Duration sweepInterval;
    private final int maxFailedApplications;
    private final TerminationPoints terminationPoints;
    private final TransientLockRetry.Bounds bounds;
    private final TransientLockRetry retry;

    /**
     * Creates the store, with no termination points.
     *
     * @param jdbcClient            the JDBC client
     * @param transactions          the transactions
     * @param sweepInterval         how far a waiting or failed event's next application moves on
     * @param maxFailedApplications the failed applications that make an event ERROR
     */
    public JdbcKeptEventStore(final JdbcClient jdbcClient, final TransactionTemplate transactions,
                              final Duration sweepInterval, final int maxFailedApplications) {
        this(jdbcClient, transactions, sweepInterval, maxFailedApplications, new NoOpTerminationPoints());
    }

    /**
     * Creates the store with the default lock timeout.
     *
     * @param jdbcClient            the JDBC client
     * @param transactions          the transactions
     * @param sweepInterval         how far a waiting or failed event's next application moves on
     * @param maxFailedApplications the failed applications that make an event ERROR
     * @param terminationPoints     told as the receipt and the failure count reach their named points
     */
    public JdbcKeptEventStore(final JdbcClient jdbcClient, final TransactionTemplate transactions,
                              final Duration sweepInterval, final int maxFailedApplications,
                              final TerminationPoints terminationPoints) {
        this(jdbcClient, transactions, sweepInterval, maxFailedApplications, terminationPoints,
                TransientLockRetry.Bounds.DEFAULTS);
    }

    /**
     * Creates the store.
     *
     * @param jdbcClient            the JDBC client
     * @param transactions          the transactions
     * @param sweepInterval         how far a waiting or failed event's next application moves on
     * @param maxFailedApplications the failed applications that make an event ERROR
     * @param terminationPoints     told as the receipt and the failure count reach their named points
     * @param bounds                the receipt's and the failure count's lock and idle-in-transaction timeouts
     */
    public JdbcKeptEventStore(final JdbcClient jdbcClient, final TransactionTemplate transactions,
                              final Duration sweepInterval, final int maxFailedApplications,
                              final TerminationPoints terminationPoints, final TransientLockRetry.Bounds bounds) {
        this(jdbcClient, transactions, sweepInterval, maxFailedApplications, terminationPoints, bounds,
                new TransientLockRetry(TransientLockRetry.JITTERED));
    }

    /**
     * Creates the store with a given retry (its pause, for tests).
     *
     * @param jdbcClient            the JDBC client
     * @param transactions          the transactions
     * @param sweepInterval         how far a waiting or failed event's next application moves on
     * @param maxFailedApplications the failed applications that make an event ERROR
     * @param terminationPoints     told as the receipt and the failure count reach their named points
     * @param bounds                the receipt's and the failure count's lock and idle-in-transaction timeouts
     * @param retry                 runs the failure count's transaction again when it lost a lock
     */
    public JdbcKeptEventStore(final JdbcClient jdbcClient, final TransactionTemplate transactions,
                              final Duration sweepInterval, final int maxFailedApplications,
                              final TerminationPoints terminationPoints, final TransientLockRetry.Bounds bounds,
                              final TransientLockRetry retry) {
        this.bounds = bounds;
        this.retry = retry;
        this.jdbcClient = jdbcClient;
        this.transactions = transactions;
        this.sweepInterval = sweepInterval;
        this.maxFailedApplications = maxFailedApplications;
        this.terminationPoints = terminationPoints;
    }

    /**
     * The receipt, in its own short transaction, bounded as each of 005's transactions is: a receipt
     * waiting on another's uncommitted receipt of the same key fails at the lock timeout and is thrown,
     * so the message is redelivered rather than holding the listener. The termination point is reached
     * before it commits. An event kept in ERROR has its row and batch read in that transaction for its
     * line, written after.
     */
    @Override
    public boolean keep(final KeptEvent event, final String errorReason) {
        final AtomicReference<OutcomeLogLine> line = new AtomicReference<>();
        final boolean kept = Boolean.TRUE.equals(transactions.execute(status -> {
            TransientLockRetry.bound(jdbcClient, bounds);
            final boolean inserted = insert(event, errorReason);
            if (inserted && errorReason != null) {
                line.set(inError(event, errorReason));
            }
            terminationPoints.reached(TerminationPoints.Point.BEFORE_RECEIPT_COMMIT);
            return inserted;
        }));
        if (line.get() != null) {
            line.get().writeTo(LOGGER);
        }
        return kept;
    }

    private boolean insert(final KeptEvent event, final String errorReason) {
        final PayloadFields payload = event.payload();
        return jdbcClient.sql("""
                        INSERT INTO bulk_event_inbox (event_id, event_name, correlation_id, bulk_id, hearing_id,
                                                      hearing_day, attempt, step, defendant_id, payload_hearing_id,
                                                      payload_defendant_id, payload_hearing_day, error_type,
                                                      error_code, last_updated_version, rules_evaluated, state,
                                                      reason, applied_at)
                        VALUES (:eventId, :eventName, :correlationId, :bulkId, :hearingId, :hearingDay, :attempt,
                                :step, :defendantId, :payloadHearingId, :payloadDefendantId, :payloadHearingDay,
                                :errorType, :errorCode, :lastUpdatedVersion, :rulesEvaluated, :state, :reason,
                                CASE WHEN :state = 'ERROR' THEN now() END)
                        ON CONFLICT (event_id, event_name) DO NOTHING""")
                .param(EVENT_ID, event.eventId())
                .param(EVENT_NAME, event.name().wireName())
                .param("correlationId", event.correlationId().value())
                .param("bulkId", event.correlationId().bulkId())
                .param("hearingId", event.correlationId().hearingId())
                .param("hearingDay", event.correlationId().hearingDay())
                .param("attempt", event.correlationId().attempt())
                .param("step", event.correlationId().step().token())
                .param("defendantId", event.correlationId().defendantId())
                .param("payloadHearingId", payload.hearingId())
                .param("payloadDefendantId", payload.defendantId())
                .param("payloadHearingDay", payload.hearingDay())
                .param("errorType", bounded(payload.errorType()))
                .param("errorCode", bounded(payload.errorCode()))
                .param("lastUpdatedVersion", payload.lastUpdatedVersion())
                .param("rulesEvaluated", payload.rulesEvaluated() == null ? null
                        : payload.rulesEvaluated().toArray(new String[0]))
                .param("state", errorReason == null ? "RECEIVED" : ERROR)
                .param("reason", errorReason)
                .update() == 1;
    }

    /** The line of an event kept in ERROR at receipt; its row and batch are read only for it. */
    private OutcomeLogLine inError(final KeptEvent event, final String errorReason) {
        final CorrelationId id = event.correlationId();
        final OutcomeLogLine.RowFacts row = jdbcClient.sql("""
                        SELECT b.batch_ref, h.status, h.read_targets::text AS read_targets
                        FROM bulk_resulting_hearing h JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                        WHERE h.bulk_id = :bulkId AND h.hearing_id = :hearingId""")
                .param("bulkId", id.bulkId())
                .param("hearingId", id.hearingId())
                .query((rs, rowNum) -> rowFacts(rs))
                .optional()
                .orElse(OutcomeLogLine.RowFacts.NONE);
        return OutcomeLogLine.about(event.eventId(), event.name().wireName()).command(id, row)
                .statuses(row.status(), row.status())
                .hearingError(event.name(), id, event.payload().errorType(), event.payload().errorCode())
                .warn(OutcomeLogLine.IN_ERROR, event.name().wireName(), errorReason);
    }

    private static OutcomeLogLine.RowFacts rowFacts(final ResultSet rs) throws SQLException {
        final String targets = rs.getString("read_targets");
        return new OutcomeLogLine.RowFacts(rs.getObject("batch_ref", UUID.class), rs.getString("status"),
                targets == null ? null : ReadTargetsJson.parse(targets));
    }

    private static String bounded(final String code) {
        return code != null && BOUNDED_CODE.matcher(code).matches() ? code : null;
    }

    /**
     * The count, in its own short transaction, run again by {@link TransientLockRetry} when it lost a lock;
     * an event it makes ERROR is logged once that commits, its row and batch read by the same statement
     * and their facts made into the line only after the commit, so a stored value the line cannot read
     * never undoes the count. It leaves another application's live read claim alone: with a token it
     * counts only while the event holds that token, with none only while the event is due (the test an
     * application with no claim locks it by), so a wait, back-off or claim another application wrote since
     * is left as it is.
     */
    @Override
    public String countFailure(final KeptEventKey key, final Optional<UUID> claimToken) {
        terminationPoints.reached(TerminationPoints.Point.BEFORE_FAILURE_COUNT);
        final Optional<Counted> counted = retry.run(() -> transactions.execute(status -> {
            TransientLockRetry.bound(jdbcClient, bounds);
            return jdbcClient.sql(COUNT_FAILURE)
                .param("max", maxFailedApplications)
                .param("sweepMillis", sweepInterval.toMillis())
                .param("token", claimToken.orElse(null))
                .param(EVENT_ID, key.eventId())
                .param(EVENT_NAME, key.eventName())
                .query((rs, rowNum) -> new Counted(rs.getString("state"), rs.getString("correlation_id"),
                        rs.getString("error_type"), rs.getString("error_code"), rs.getObject("batch_ref", UUID.class),
                        rs.getString("status"), rs.getString("read_targets")))
                .optional();
        }));
        counted.filter(made -> ERROR.equals(made.state()))
                .ifPresent(made -> failedRepeatedly(key, made).writeTo(LOGGER));
        return counted.map(Counted::state).orElseGet(() -> stillReceived(key) ? NOT_COUNTED : SETTLED);
    }

    /** Whether the event is still RECEIVED: a count that matched nothing then left another application's claim. */
    private boolean stillReceived(final KeptEventKey key) {
        return jdbcClient.sql("""
                        SELECT 1 FROM bulk_event_inbox
                        WHERE event_id = :eventId AND event_name = :eventName AND state = 'RECEIVED'""")
                .param(EVENT_ID, key.eventId())
                .param(EVENT_NAME, key.eventName())
                .query(Integer.class)
                .optional()
                .isPresent();
    }

    /** The line of an event made ERROR by its failed applications, its row's facts read after the count committed. */
    private static OutcomeLogLine failedRepeatedly(final KeptEventKey key, final Counted counted) {
        final OutcomeLogLine line = OutcomeLogLine.about(key.eventId(), key.eventName());
        final Optional<CorrelationId> id = CorrelationId.parse(counted.correlationId());
        final OutcomeLogLine.RowFacts row = new OutcomeLogLine.RowFacts(counted.batchRef(), counted.status(),
                targetsForTheLine(counted.readTargets()));
        if (id.isPresent()) {
            line.command(id.get(), row);
            OutcomeEventName.fromWireName(key.eventName()).ifPresent(name ->
                    line.hearingError(name, id.get(), counted.errorType(), counted.errorCode()));
        }
        return line.statuses(row.status(), row.status())
                .warn(OutcomeLogLine.IN_ERROR, key.eventName(), FAILED_REPEATEDLY);
    }

    /**
     * The row's read targets, for the line only. A stored value that cannot be read leaves them out of the
     * line (an attendance's defendant position is then not shown); the count it follows has committed.
     */
    private static ReadTargets targetsForTheLine(final String stored) {
        ReadTargets targets = null;
        if (stored != null) {
            try {
                targets = ReadTargetsJson.parse(stored);
            } catch (final JacksonException | IllegalArgumentException unreadable) {
                LOGGER.warn("Kept event in ERROR logged without its row's read targets, which could not be read: "
                        + "cause={}", unreadable.getClass().getSimpleName());
            }
        }
        return targets;
    }

    @Override
    public List<KeptEventKey> due(final int limit) {
        return jdbcClient.sql("""
                        SELECT event_id, event_name FROM bulk_event_inbox
                        WHERE state = 'RECEIVED' AND next_apply_at <= now()
                        ORDER BY next_apply_at, event_id, event_name
                        LIMIT :limit""")
                .param("limit", limit)
                .query((rs, rowNum) -> new KeptEventKey(rs.getObject("event_id", UUID.class),
                        rs.getString("event_name")))
                .list();
    }

    /**
     * A counted failure: the state it left the event in, and what its line needs, as stored.
     *
     * @param state         the state
     * @param correlationId the kept correlation id
     * @param errorType     hearing's stored error type, or null
     * @param errorCode     hearing's stored error code, or null
     * @param batchRef      the batch's reference, or null
     * @param status        the row's status, or null
     * @param readTargets   the row's stored read targets, unparsed, or null
     */
    private record Counted(String state, String correlationId, String errorType, String errorCode, UUID batchRef,
                           String status, String readTargets) {
    }
}

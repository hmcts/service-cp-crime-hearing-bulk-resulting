package uk.gov.hmcts.cp.bulkresulting.events.persistence;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEvent;
import uk.gov.hmcts.cp.bulkresulting.events.KeptEventKey;
import uk.gov.hmcts.cp.bulkresulting.events.PayloadFields;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.port.NoOpTerminationPoints;
import uk.gov.hmcts.cp.bulkresulting.events.port.TerminationPoints;

/**
 * {@code bulk_event_inbox}. Stores only the ids, the correlation id's parts and the bounded payload
 * fields 005's data model names; never the payload, a name or free text (FR-008).
 */
public class JdbcKeptEventStore implements KeptEventStore {

    private static final Logger LOGGER = LoggerFactory.getLogger(JdbcKeptEventStore.class);
    private static final Pattern BOUNDED_CODE = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    private static final String EVENT_ID = "eventId";
    private static final String EVENT_NAME = "eventName";
    private static final String ERROR = "ERROR";

    private final JdbcClient jdbcClient;
    private final TransactionTemplate transactions;
    private final Duration sweepInterval;
    private final int maxFailedApplications;
    private final TerminationPoints terminationPoints;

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
     * Creates the store.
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
        this.jdbcClient = jdbcClient;
        this.transactions = transactions;
        this.sweepInterval = sweepInterval;
        this.maxFailedApplications = maxFailedApplications;
        this.terminationPoints = terminationPoints;
    }

    @Override
    public boolean keep(final KeptEvent event, final String errorReason) {
        final boolean kept = Boolean.TRUE.equals(transactions.execute(status -> insert(event, errorReason)));
        if (kept && errorReason != null) {
            LOGGER.warn("Kept event in ERROR: event={}, reason={}", event.name().wireName(), errorReason);
        }
        return kept;
    }

    /** The receipt, in its own short transaction: the termination point reached before it commits. */
    private boolean insert(final KeptEvent event, final String errorReason) {
        final PayloadFields payload = event.payload();
        final boolean kept = jdbcClient.sql("""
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
                .param("state", errorReason == null ? "RECEIVED" : "ERROR")
                .param("reason", errorReason)
                .update() == 1;
        terminationPoints.reached(TerminationPoints.Point.BEFORE_RECEIPT_COMMIT);
        return kept;
    }

    private static String bounded(final String code) {
        return code != null && BOUNDED_CODE.matcher(code).matches() ? code : null;
    }

    @Override
    public String countFailure(final KeptEventKey key) {
        terminationPoints.reached(TerminationPoints.Point.BEFORE_FAILURE_COUNT);
        final String state = transactions.execute(status -> jdbcClient.sql("""
                        UPDATE bulk_event_inbox
                           SET failure_count = failure_count + 1,
                               state = CASE WHEN failure_count + 1 >= :max THEN 'ERROR' ELSE 'RECEIVED' END,
                               reason = CASE WHEN failure_count + 1 >= :max THEN 'FAILED_REPEATEDLY'
                                             ELSE 'APPLY_FAILED' END,
                               applied_at = CASE WHEN failure_count + 1 >= :max THEN now() END,
                               read_claim_token = NULL,
                               next_apply_at = now() + :sweepMillis * interval '1 millisecond'
                         WHERE event_id = :eventId AND event_name = :eventName AND state = 'RECEIVED'
                        RETURNING state""")
                .param("max", maxFailedApplications)
                .param("sweepMillis", sweepInterval.toMillis())
                .param(EVENT_ID, key.eventId())
                .param(EVENT_NAME, key.eventName())
                .query(String.class)
                .optional()
                .orElse("SETTLED"));
        if (ERROR.equals(state)) {
            LOGGER.warn("Kept event in ERROR: event={}, reason=FAILED_REPEATEDLY", key.eventName());
        }
        return state;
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
}

package uk.gov.hmcts.cp.bulkresulting.batch;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchStoreUnavailableException;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchSummaryView;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchView;
import uk.gov.hmcts.cp.bulkresulting.submit.NewBatch;
import uk.gov.hmcts.cp.bulkresulting.submit.RecordedBatch;
import uk.gov.hmcts.cp.bulkresulting.submit.Submission;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitResult;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BatchRecords;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BatchStore;

/**
 * The submit's writes to the batch store (003 plan, Taking the hearings): one READ COMMITTED
 * transaction, bounded by lock, statement and idle timeouts, records the batch and one row per
 * requested hearing.
 *
 * <ol>
 *     <li>The batch is inserted IN_PROGRESS, {@code ON CONFLICT (bulk_id) DO NOTHING}; nothing inserted
 *     means a submit with this {@code bulkId} committed first, and the caller replays.</li>
 *     <li>Rows are inserted in ascending hearing id order (PostgreSQL's), so overlapping submits wait
 *     on each other in one order and cannot deadlock: PENDING and due at once, under the in-flight
 *     unique index, {@code ON CONFLICT ... DO NOTHING}.</li>
 *     <li>A hearing not inserted is held by another batch: its row is NOT_TAKEN naming the holder.
 *     When the holder finished in between, the hearing is taken again, at most five passes in all.</li>
 *     <li>The counts are set; with nothing taken the batch is REFUSED.</li>
 * </ol>
 *
 * <p>Not built in this slice: the read back after an uncertain commit (003 plan); any store failure
 * is 503 and writes nothing that the transaction did not commit.</p>
 */
public class JdbcBatchStore implements BatchStore, BatchRecords {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final int MAX_PASSES = 5;
    private static final String BULK_ID = "bulkId";
    private static final String HEARING_ID = "hearingId";
    private static final String IN_FLIGHT = "('PENDING', 'IN_PROGRESS', 'UNCONFIRMED')";
    /** PostgreSQL orders uuid by unsigned bytes, which is the order of their lowercase text. */
    private static final Comparator<UUID> POSTGRES_ORDER =
            Comparator.comparing(id -> id.toString().toLowerCase(Locale.ROOT));

    private final JdbcClient jdbcClient;
    private final TransactionTemplate transactions;
    private final TransactionTemplate readOnly;
    private final Timeouts timeouts;

    /**
     * The take's bounds.
     *
     * @param lockTimeout      PostgreSQL {@code lock_timeout}, for example {@code 2s}
     * @param statementTimeout PostgreSQL {@code statement_timeout}
     * @param idleTimeout      PostgreSQL {@code idle_in_transaction_session_timeout}
     */
    public record Timeouts(String lockTimeout, String statementTimeout, String idleTimeout) {
    }

    /**
     * Creates the store.
     *
     * @param jdbcClient   the JDBC client
     * @param transactions the transactions the take runs in (READ COMMITTED)
     * @param timeouts     the take's bounds
     */
    public JdbcBatchStore(final JdbcClient jdbcClient, final TransactionTemplate transactions, final Timeouts timeouts) {
        this.jdbcClient = jdbcClient;
        this.transactions = new TransactionTemplate(transactions.getTransactionManager(), transactions);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.readOnly = new TransactionTemplate(transactions.getTransactionManager());
        this.readOnly.setReadOnly(true);
        this.readOnly.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.timeouts = timeouts;
    }

    @Override
    public Optional<RecordedBatch> find(final UUID bulkId) {
        try {
            return readOnly.execute(status -> jdbcClient.sql(
                            "SELECT created_by, request_hash, status FROM bulk_resulting WHERE bulk_id = :bulkId")
                    .param(BULK_ID, bulkId)
                    .query((rs, rowNum) -> new Recorded(rs.getObject("created_by", UUID.class),
                            rs.getString("request_hash"), rs.getString("status")))
                    .optional()
                    .map(recorded -> new RecordedBatch(recorded.createdBy(), recorded.requestHash(),
                            answer(bulkId, recorded.status()))));
        } catch (final DataAccessException | TransactionException failure) {
            throw new BatchStoreUnavailableException("The batch store could not be read", failure);
        }
    }

    /** The batch columns a replay reads, before its rows are counted. */
    private record Recorded(UUID createdBy, String requestHash, String status) {
    }

    private SubmitResult answer(final UUID bulkId, final String status) {
        final List<UUID> notTaken = jdbcClient.sql("""
                        SELECT hearing_id FROM bulk_resulting_hearing
                        WHERE bulk_id = :bulkId AND status = 'NOT_TAKEN' ORDER BY hearing_id""")
                .param(BULK_ID, bulkId)
                .query(UUID.class)
                .list();
        final int hearingCount = jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing WHERE bulk_id = :bulkId")
                .param(BULK_ID, bulkId)
                .query(Integer.class)
                .single();
        return "REFUSED".equals(status)
                ? new SubmitResult.NoneTaken(bulkId, notTaken)
                : new SubmitResult.Accepted(bulkId, hearingCount - notTaken.size(), notTaken);
    }

    /** Not built yet: the seam reads nothing. */
    @Override
    public Optional<BatchView> batch(final UUID bulkId) {
        return Optional.empty();
    }

    /** Not built yet: the seam reads nothing. */
    @Override
    public List<BatchSummaryView> atCourt(final UUID courtCentreId, final int days) {
        return List.of();
    }

    @Override
    public Optional<SubmitResult> take(final NewBatch batch) {
        try {
            return transactions.execute(status -> {
                bound();
                Optional<SubmitResult> result = Optional.empty();
                if (insertBatch(batch)) {
                    result = Optional.of(insertRows(batch));
                }
                return result;
            });
        } catch (final DataAccessException | TransactionException failure) {
            throw new BatchStoreUnavailableException("The batch store could not take the hearings", failure);
        }
    }

    private void bound() {
        jdbcClient.sql("""
                        SELECT set_config('lock_timeout', :lock, true),
                               set_config('statement_timeout', :statement, true),
                               set_config('idle_in_transaction_session_timeout', :idle, true)""")
                .param("lock", timeouts.lockTimeout())
                .param("statement", timeouts.statementTimeout())
                .param("idle", timeouts.idleTimeout())
                .query((rs, rowNum) -> rowNum)
                .list();
    }

    private boolean insertBatch(final NewBatch batch) {
        final Submission submission = batch.submission();
        return jdbcClient.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk,
                                                    template_validation_mode, batch_ref, status, hearing_count)
                        VALUES (:bulkId, :createdBy, :requestHash, :court, :day, :day, CAST(:template AS jsonb),
                                :attendance, CAST(:clerk AS jsonb), :mode, :batchRef, 'IN_PROGRESS', :count)
                        ON CONFLICT (bulk_id) DO NOTHING""")
                .param(BULK_ID, submission.bulkId())
                .param("createdBy", batch.createdBy())
                .param("requestHash", batch.requestHash())
                .param("court", submission.courtCentreId())
                .param("day", submission.hearingDate())
                .param("template", MAPPER.writeValueAsString(templateJson(submission.template())))
                .param("attendance", submission.attendanceType().name())
                .param("clerk", MAPPER.writeValueAsString(Map.of("userId", batch.courtClerk().userId().toString(),
                        "firstName", batch.courtClerk().firstName(), "lastName", batch.courtClerk().lastName())))
                .param("mode", batch.mode().value())
                .param("batchRef", batch.batchRef())
                .param("count", submission.hearingIds().size())
                .update() == 1;
    }

    @SuppressWarnings("PMD.AvoidInstantiatingObjectsInLoops")
    private SubmitResult insertRows(final NewBatch batch) {
        final UUID bulkId = batch.submission().bulkId();
        List<UUID> remaining = batch.submission().hearingIds().stream().sorted(POSTGRES_ORDER).toList();
        final List<UUID> notTaken = new ArrayList<>();
        int taken = 0;
        for (int pass = 1; pass <= MAX_PASSES && !remaining.isEmpty(); pass++) {
            final List<UUID> retry = new ArrayList<>();
            for (final UUID hearingId : remaining) {
                final List<UUID> caseIds = batch.caseIdsByHearing().getOrDefault(hearingId, List.of());
                if (insertPending(bulkId, hearingId, caseIds)) {
                    taken++;
                } else {
                    final Optional<UUID> holder = holder(hearingId);
                    if (holder.isPresent()) {
                        insertNotTaken(bulkId, hearingId, caseIds, holder.get());
                        notTaken.add(hearingId);
                    } else {
                        retry.add(hearingId);
                    }
                }
            }
            remaining = retry;
        }
        if (!remaining.isEmpty()) {
            throw new BatchStoreUnavailableException("The take did not settle every hearing after "
                    + MAX_PASSES + " passes", null);
        }
        final boolean refused = taken == 0;
        jdbcClient.sql("""
                        UPDATE bulk_resulting SET not_taken_count = :notTaken, status = :status
                        WHERE bulk_id = :bulkId""")
                .param("notTaken", notTaken.size())
                .param("status", refused ? "REFUSED" : "IN_PROGRESS")
                .param(BULK_ID, bulkId)
                .update();
        final List<UUID> notTakenSorted = notTaken.stream().sorted(POSTGRES_ORDER).toList();
        return refused
                ? new SubmitResult.NoneTaken(bulkId, notTakenSorted)
                : new SubmitResult.Accepted(bulkId, taken, notTakenSorted);
    }

    private boolean insertPending(final UUID bulkId, final UUID hearingId, final List<UUID> caseIds) {
        return !jdbcClient.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, case_ids, status, next_attempt_at)
                        VALUES (:bulkId, :hearingId, :caseIds, 'PENDING', now())
                        ON CONFLICT (hearing_id) WHERE status IN %s DO NOTHING
                        RETURNING hearing_id""".formatted(IN_FLIGHT))
                .param(BULK_ID, bulkId)
                .param(HEARING_ID, hearingId)
                .param("caseIds", caseIds.toArray(new UUID[0]))
                .query(UUID.class)
                .list()
                .isEmpty();
    }

    private Optional<UUID> holder(final UUID hearingId) {
        return jdbcClient.sql("SELECT bulk_id FROM bulk_resulting_hearing WHERE hearing_id = :hearingId AND status IN "
                        + IN_FLIGHT)
                .param(HEARING_ID, hearingId)
                .query(UUID.class)
                .optional();
    }

    private void insertNotTaken(final UUID bulkId, final UUID hearingId, final List<UUID> caseIds,
                                final UUID holder) {
        jdbcClient.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, case_ids, status, taken_by_bulk_id)
                        VALUES (:bulkId, :hearingId, :caseIds, 'NOT_TAKEN', :holder)""")
                .param(BULK_ID, bulkId)
                .param(HEARING_ID, hearingId)
                .param("caseIds", caseIds.toArray(new UUID[0]))
                .param("holder", holder)
                .update();
    }

    private static List<Map<String, Object>> templateJson(final List<TemplateLine> template) {
        return template.stream().map(JdbcBatchStore::lineJson).toList();
    }

    private static Map<String, Object> lineJson(final TemplateLine line) {
        final Map<String, Object> json = new LinkedHashMap<>();
        putIfPresent(json, "lineId", line.lineId());
        json.put("childLineIds", line.childLineIds().stream().map(UUID::toString).toList());
        putIfPresent(json, "resultDefinitionId", line.resultDefinitionId());
        putIfPresent(json, "shortCode", line.shortCode());
        putIfPresent(json, "resultLabel", line.resultLabel());
        putIfPresent(json, "level", line.level() == null ? null : line.level().name());
        putIfPresent(json, "category", line.category());
        putIfPresent(json, "nonStandaloneAncillaryResult", line.nonStandaloneAncillaryResult());
        putIfPresent(json, "autoPopulateBooleanResult", line.autoPopulateBooleanResult());
        json.put("prompts", line.prompts().stream().map(JdbcBatchStore::promptJson).toList());
        return json;
    }

    private static Map<String, Object> promptJson(final TemplatePrompt prompt) {
        final Map<String, Object> json = new LinkedHashMap<>();
        putIfPresent(json, "id", prompt.id());
        putIfPresent(json, "promptRef", prompt.promptRef());
        putIfPresent(json, "label", prompt.label());
        putIfPresent(json, "value", prompt.value());
        putIfPresent(json, "welshValue", prompt.welshValue());
        return json;
    }

    private static void putIfPresent(final Map<String, Object> json, final String field, final Object value) {
        if (value != null) {
            json.put(field, value instanceof UUID id ? id.toString() : value);
        }
    }
}

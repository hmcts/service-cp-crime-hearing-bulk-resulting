package uk.gov.hmcts.cp.bulkresulting.batch;

import java.sql.Array;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchDataCorruptedException;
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
 * <p>Any store failure before the take's {@code COMMIT} is sent is 503 and writes nothing. A failure
 * after it is sent and before it is acknowledged leaves the outcome uncertain: the batch is then read
 * back by its {@code bulkId} on a fresh connection and the take answers as a replay would (003 plan,
 * Uncertain commit; {@link #take}). When that read finds no batch, or fails too, the answer is 503 and
 * the batch may still be recorded: a read that finds nothing cannot prove the original {@code COMMIT}
 * will not complete after it. A resend with the same {@code bulkId} then settles it as a replay.</p>
 *
 * <p>It also serves the support reads (003 FR-026 to FR-028, {@link BatchRecords}): read-only, with
 * {@code days} judged against the database's clock; the values are returned as stored, for the web
 * mapper to judge, the hearing and not-taken counts included (no arithmetic on them here, so a count
 * that would overflow is judged, not a store failure). Every read (the batch with its rows, the batches at a court, the replay read and the
 * read back) runs under its own {@code statement_timeout} and {@code idle_in_transaction_session_timeout}
 * ({@link ReadTimeouts}, {@code bulkresulting.submit.reads.*}; dev team decision, 22 Dec 2026), so a read held
 * up by a lock answers 503 instead of holding a pooled connection.</p>
 */
public class JdbcBatchStore implements BatchStore, BatchRecords {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final int MAX_PASSES = 5;
    private static final String BULK_ID = "bulkId";
    private static final String HEARING_ID = "hearingId";
    private static final String STATUS = "status";
    private static final String REFERENCE = "reference";
    private static final String IN_FLIGHT = "('PENDING', 'IN_PROGRESS', 'UNCONFIRMED')";
    /** PostgreSQL orders uuid by unsigned bytes, which is the order of their lowercase text. */
    private static final Comparator<UUID> POSTGRES_ORDER =
            Comparator.comparing(id -> id.toString().toLowerCase(Locale.ROOT));

    private final JdbcClient jdbcClient;
    private final TransactionTemplate transactions;
    private final TransactionTemplate readOnly;
    private final Timeouts timeouts;
    private final ReadTimeouts readTimeouts;
    private final Hooks hooks;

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
     * The batch reads' bounds: {@link #batch}, with its rows, {@link #atCourt}, the replay read and the
     * read back after an uncertain commit.
     *
     * @param statementTimeout PostgreSQL {@code statement_timeout}, for example {@code 5s}
     * @param idleTimeout      PostgreSQL {@code idle_in_transaction_session_timeout}
     */
    public record ReadTimeouts(String statementTimeout, String idleTimeout) {
    }

    /**
     * The store test hook: points at which a test fails the store's connection or changes what another
     * batch holds, so that the take's bounds, its passes and the uncertain commit can be shown against a
     * real database. The service runs with {@link #NONE}.
     */
    public interface Hooks {

        /** Does nothing at any point. */
        Hooks NONE = new Hooks() {
        };

        /**
         * Called at the start of each pass of the take.
         *
         * @param pass the pass, from 1
         */
        default void beforePass(final int pass) {
            // nothing by default
        }

        /**
         * Called when a hearing's row was not inserted, before its holder is read.
         *
         * @param hearingId the hearing
         */
        default void onConflict(final UUID hearingId) {
            // nothing by default
        }

        /** Called once the take's work is done, just before its {@code COMMIT} is sent. */
        default void beforeCommit() {
            // nothing by default
        }

        /** Called once the take's {@code COMMIT} has succeeded, before its answer is returned. */
        default void afterCommit() {
            // nothing by default
        }

        /** Called before the batch is read back after an uncertain commit. */
        default void beforeReadBack() {
            // nothing by default
        }

        /** Called by {@link JdbcBatchStore#batch} between reading the batch and reading its rows. */
        default void beforeRows() {
            // nothing by default
        }
    }

    /**
     * Creates the store.
     *
     * @param jdbcClient   the JDBC client
     * @param transactions the transactions the take runs in (READ COMMITTED)
     * @param timeouts     the take's bounds
     */
    public JdbcBatchStore(final JdbcClient jdbcClient, final TransactionTemplate transactions, final Timeouts timeouts) {
        this(jdbcClient, transactions, timeouts, new ReadTimeouts(timeouts.statementTimeout(), timeouts.idleTimeout()));
    }

    /**
     * Creates the store.
     *
     * @param jdbcClient   the JDBC client
     * @param transactions the transactions the take runs in (READ COMMITTED)
     * @param timeouts     the take's bounds
     * @param readTimeouts the batch reads' bounds
     */
    public JdbcBatchStore(final JdbcClient jdbcClient, final TransactionTemplate transactions, final Timeouts timeouts,
                          final ReadTimeouts readTimeouts) {
        this(jdbcClient, transactions, timeouts, readTimeouts, Hooks.NONE);
    }

    /**
     * Creates the store with a test hook.
     *
     * @param jdbcClient   the JDBC client
     * @param transactions the transactions the take runs in (READ COMMITTED)
     * @param timeouts     the take's bounds
     * @param readTimeouts the batch reads' bounds
     * @param hooks        the store test hook; {@link Hooks#NONE} outside tests
     */
    public JdbcBatchStore(final JdbcClient jdbcClient, final TransactionTemplate transactions, final Timeouts timeouts,
                          final ReadTimeouts readTimeouts, final Hooks hooks) {
        this.jdbcClient = jdbcClient;
        this.transactions = new TransactionTemplate(transactions.getTransactionManager(), transactions);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.readOnly = new TransactionTemplate(transactions.getTransactionManager());
        this.readOnly.setReadOnly(true);
        this.readOnly.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.timeouts = timeouts;
        this.readTimeouts = readTimeouts;
        this.hooks = hooks;
    }

    @Override
    public Optional<RecordedBatch> find(final UUID bulkId) {
        try {
            return readOnly.execute(status -> boundRead().sql(
                            "SELECT created_by, request_hash, status, batch_ref FROM bulk_resulting"
                                    + " WHERE bulk_id = :bulkId")
                    .param(BULK_ID, bulkId)
                    .query((rs, rowNum) -> new Recorded(rs.getObject("created_by", UUID.class),
                            rs.getString("request_hash"), rs.getString(STATUS),
                            rs.getObject("batch_ref", UUID.class)))
                    .optional()
                    .map(recorded -> new RecordedBatch(recorded.createdBy(), recorded.requestHash(),
                            answer(bulkId, recorded.status()), recorded.batchRef())));
        } catch (final DataAccessException | TransactionException failure) {
            throw new BatchStoreUnavailableException("The batch store could not be read", failure);
        }
    }

    /** The batch columns a replay reads, before its rows are counted, with the reference kept for telemetry. */
    private record Recorded(UUID createdBy, String requestHash, String status, UUID batchRef) {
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

    /**
     * Reads the batch and its rows in one read-only snapshot. The short codes are taken from the stored
     * template in the database, so no prompt value is read; the court clerk is not read. Every line gives
     * one entry, in template order: a line with no short code string (absent, null, not a string, or the
     * line not an object; the submit never stores one, as the contract requires it) gives a null entry,
     * and a template that is not an array gives no list at all, so the web mapper refuses the batch as
     * corrupted (503 {@code BATCH_DATA_CORRUPTED}; dev team decision, 22 Dec 2026) rather than leaving the
     * line out or failing here. A null case id is passed on the same way; a {@code case_ids} array of
     * another shape cannot be, so it is refused here as corrupted ({@link #asStored}).
     */
    @Override
    public Optional<BatchView> batch(final UUID bulkId) {
        try {
            return readOnly.execute(status -> boundRead().sql("""
                            SELECT bulk_id, COALESCE(batch_ref, bulk_id)::text AS reference, created_at, created_by,
                                   court_centre_id, hearing_date, status,
                                   COALESCE(attendance_type, 'NOT_PRESENT') AS attendance_type,
                                   template_validation_mode,
                                   CASE WHEN jsonb_typeof(template) = 'array' THEN
                                       ARRAY(SELECT CASE WHEN jsonb_typeof(line -> 'shortCode') = 'string'
                                                         THEN line ->> 'shortCode' END
                                             FROM jsonb_array_elements(template) WITH ORDINALITY AS l(line, n)
                                             ORDER BY n)
                                   END AS short_codes,
                                   hearing_count, not_taken_count
                            FROM bulk_resulting WHERE bulk_id = :bulkId""")
                    .param(BULK_ID, bulkId)
                    .query((rs, rowNum) -> new BatchView(rs.getObject("bulk_id", UUID.class),
                            rs.getString(REFERENCE), rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                            rs.getObject("created_by", UUID.class), rs.getObject("court_centre_id", UUID.class),
                            rs.getObject("hearing_date", LocalDate.class), rs.getString(STATUS),
                            rs.getString("attendance_type"), rs.getString("template_validation_mode"),
                            asStored(rs.getArray("short_codes"), String[].class, rs.getString(REFERENCE),
                                    "bulk_resulting.template", "short codes"),
                            rs.getInt("hearing_count"), rs.getInt("not_taken_count"),
                            rows(bulkId, rs.getString(REFERENCE))))
                    .optional());
        } catch (final DataAccessException | TransactionException failure) {
            throw new BatchStoreUnavailableException("The batch store could not be read", failure);
        }
    }

    private List<BatchView.Row> rows(final UUID bulkId, final String reference) {
        hooks.beforeRows();
        return jdbcClient.sql("""
                        SELECT hearing_id, status, case_ids, taken_by_bulk_id, step, failure_code, updated_at
                        FROM bulk_resulting_hearing WHERE bulk_id = :bulkId ORDER BY hearing_id""")
                .param(BULK_ID, bulkId)
                .query((rs, rowNum) -> new BatchView.Row(rs.getObject("hearing_id", UUID.class),
                        rs.getString(STATUS), asStored(rs.getArray("case_ids"), UUID[].class, reference,
                                "bulk_resulting_hearing.case_ids", "case ids"),
                        rs.getObject("taken_by_bulk_id", UUID.class), rs.getString("step"),
                        rs.getString("failure_code"), rs.getObject("updated_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    /**
     * A SQL array as stored, its null entries kept and a SQL NULL kept as null, for the web mapper to
     * judge; {@link List#of} would throw on either. An array of another shape (a multi-dimensional
     * {@code case_ids}, which the column type admits) cannot be passed on as a list, so the batch is
     * refused here as corrupted (503 {@code BATCH_DATA_CORRUPTED}), never a 500.
     */
    private static <T> List<T> asStored(final Array array, final Class<T[]> type, final String reference,
                                        final String column, final String entries) throws SQLException {
        final List<T> stored;
        if (array == null) {
            stored = null;
        } else {
            final Object values = array.getArray();
            if (!type.isInstance(values)) {
                throw new BatchDataCorruptedException(reference, column,
                        column + " is not a one-dimensional array of " + entries);
            }
            stored = Arrays.asList(type.cast(values));
        }
        return stored;
    }

    /** Reads the batches at the court created in the {@code days} × 24 hours before the database's now. */
    @Override
    public List<BatchSummaryView> atCourt(final UUID courtCentreId, final int days) {
        try {
            return readOnly.execute(status -> boundRead().sql("""
                            SELECT bulk_id, COALESCE(batch_ref, bulk_id)::text AS reference, created_at, created_by,
                                   hearing_date, status, hearing_count, not_taken_count
                            FROM bulk_resulting
                            WHERE court_centre_id = :court AND created_at >= now() - make_interval(hours => 24 * :days)
                            ORDER BY created_at DESC, bulk_id""")
                    .param("court", courtCentreId)
                    .param("days", days)
                    .query((rs, rowNum) -> new BatchSummaryView(rs.getObject("bulk_id", UUID.class),
                            rs.getString(REFERENCE), rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                            rs.getObject("created_by", UUID.class), rs.getObject("hearing_date", LocalDate.class),
                            rs.getString(STATUS), rs.getInt("hearing_count"), rs.getInt("not_taken_count")))
                    .list());
        } catch (final DataAccessException | TransactionException failure) {
            throw new BatchStoreUnavailableException("The batch store could not be read", failure);
        }
    }

    /**
     * Takes the hearings. Should the store fail once the take's work is done and its {@code COMMIT} sent
     * (the commit not acknowledged), the batch is read back by its {@code bulkId} on a fresh connection
     * (003 plan, Uncertain commit; {@link #readBack}).
     */
    @Override
    public Optional<SubmitResult> take(final NewBatch batch) {
        final AtomicBoolean commitSent = new AtomicBoolean();
        Optional<SubmitResult> answer;
        try {
            answer = transactions.execute(status -> {
                bound();
                Optional<SubmitResult> result = Optional.empty();
                if (insertBatch(batch)) {
                    result = Optional.of(insertRows(batch));
                }
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        hooks.afterCommit();
                    }
                });
                hooks.beforeCommit();
                commitSent.set(true);
                return result;
            });
        } catch (final DataAccessException | TransactionException failure) {
            if (!commitSent.get()) {
                throw new BatchStoreUnavailableException("The batch store could not take the hearings", failure);
            }
            answer = readBack(batch, failure);
        }
        return answer;
    }

    /**
     * Settles a take whose {@code COMMIT} was sent but not acknowledged, by reading the batch back by its
     * {@code bulkId} on a fresh connection (003 plan, Uncertain commit). What was found decides:
     * <ul>
     *     <li>found, kept by this take (the same submitter, fingerprint and telemetry reference): its
     *     recorded answer, 202 or 409 {@code NO_HEARINGS_TAKEN}, exactly as a replay;</li>
     *     <li>found, kept by another submit with this {@code bulkId} that committed in between: empty, as
     *     a take that lost to a commit, so the caller replays it ({@code BULK_ID_REUSED} for another
     *     submitter or other content);</li>
     *     <li>not found: 503; the batch may still be recorded, since the original {@code COMMIT} may
     *     complete after the read, and a resend with the same {@code bulkId} settles it as a replay (it
     *     finds the batch once that commit has landed, or waits on the {@code bulk_id} key until it has);</li>
     *     <li>the read failing too: 503; the batch may still be recorded, and a resend with the same
     *     {@code bulkId} settles it as a replay.</li>
     * </ul>
     */
    private Optional<SubmitResult> readBack(final NewBatch batch, final RuntimeException uncertain) {
        final Optional<RecordedBatch> found;
        try {
            hooks.beforeReadBack();
            found = find(batch.submission().bulkId());
        } catch (final BatchStoreUnavailableException | DataAccessException unread) {
            final BatchStoreUnavailableException unavailable = new BatchStoreUnavailableException(
                    "The take's commit was not acknowledged and the batch could not be read back; it may still be"
                            + " recorded, and a resend with the same bulkId settles it as a replay", uncertain);
            unavailable.addSuppressed(unread);
            throw unavailable;
        }
        final RecordedBatch recorded = found.orElseThrow(() -> new BatchStoreUnavailableException(
                "The take's commit was not acknowledged and no batch was found under its bulkId; it may still be"
                        + " recorded, and a resend with the same bulkId settles it as a replay", uncertain));
        return keptBy(recorded, batch) ? Optional.of(recorded.answer()) : Optional.empty();
    }

    private static boolean keptBy(final RecordedBatch recorded, final NewBatch batch) {
        return recorded.createdBy().equals(batch.createdBy()) && recorded.requestHash().equals(batch.requestHash())
                && Objects.equals(recorded.batchRef(), batch.batchRef());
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

    /**
     * Bounds the read-only transaction it is called in, as {@link #bound()} bounds the take: a statement
     * running past {@code statement_timeout}, or the transaction left idle past
     * {@code idle_in_transaction_session_timeout}, ends with a store failure (503).
     *
     * @return the JDBC client, for the read that follows
     */
    private JdbcClient boundRead() {
        jdbcClient.sql("""
                        SELECT set_config('statement_timeout', :statement, true),
                               set_config('idle_in_transaction_session_timeout', :idle, true)""")
                .param("statement", readTimeouts.statementTimeout())
                .param("idle", readTimeouts.idleTimeout())
                .query((rs, rowNum) -> rowNum)
                .list();
        return jdbcClient;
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
            hooks.beforePass(pass);
            final List<UUID> retry = new ArrayList<>();
            for (final UUID hearingId : remaining) {
                final List<UUID> caseIds = batch.caseIdsByHearing().getOrDefault(hearingId, List.of());
                if (insertPending(bulkId, hearingId, caseIds)) {
                    taken++;
                } else {
                    hooks.onConflict(hearingId);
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

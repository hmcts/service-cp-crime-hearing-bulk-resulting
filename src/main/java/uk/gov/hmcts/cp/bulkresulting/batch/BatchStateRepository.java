package uk.gov.hmcts.cp.bulkresulting.batch;

import java.time.LocalDate;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchSnapshot;
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchState;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkDraftVersions;

/**
 * The search's reads of the batch store (solution design §6 step 3, §9).
 *
 * <ul>
 *     <li><b>In flight:</b> a hearing with a row in PENDING, IN_PROGRESS or UNCONFIRMED is hidden.</li>
 *     <li><b>Shared by bulk:</b> a hearing with a SUCCESS or SHARED_ELSEWHERE row in any batch for
 *     the searched hearing date is hidden, whatever newer rows say.</li>
 *     <li><b>Failed to share:</b> the label comes from the hearing's latest attempt: its row, not
 *     NOT_TAKEN, in the most recently created batch, then the higher {@code bulk_id} in
 *     PostgreSQL's (unsigned) uuid order, when that row is one of
 *     {@link LabelStatuses#FAILED_TO_SHARE}. When a row was last updated does not count.</li>
 *     <li><b>In-flight count:</b> the caller's own in-flight hearings, for the banner.</li>
 * </ul>
 *
 * <p>The snapshot reads all of these, and bulk's own draft versions, in one read-only
 * {@code REPEATABLE READ} transaction: no lock, no network call, and one view of what was committed,
 * so a batch committed while it runs is in all of what it returns or in none of it.</p>
 */
public class BatchStateRepository implements BatchState {

    private static final String STATUSES = "statuses";
    private static final String HEARING_IDS = "hearingIds";

    private final JdbcClient jdbcClient;
    private final TransactionTemplate snapshotTransaction;
    private final BulkDraftVersions draftVersions;

    /**
     * Creates the repository.
     *
     * @param jdbcClient    the JDBC client
     * @param transactions  the transactions the snapshot runs in; it runs read-only at
     *                      {@code REPEATABLE READ}, in a new transaction, whatever the template's
     *                      own settings
     * @param draftVersions bulk's own draft versions, read inside the snapshot
     */
    public BatchStateRepository(final JdbcClient jdbcClient, final TransactionTemplate transactions,
                                final BulkDraftVersions draftVersions) {
        this.jdbcClient = jdbcClient;
        final TransactionTemplate snapshot = new TransactionTemplate(
                Objects.requireNonNull(transactions.getTransactionManager(), "transactionManager"), transactions);
        // Its own transaction, so a caller's transaction never strips the read-only REPEATABLE READ settings.
        snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshotTransaction = snapshot;
        this.draftVersions = draftVersions;
    }

    /**
     * Reads the snapshot that decides the search.
     *
     * @param hearingIds  the hearings
     * @param hearingDate the searched hearing date
     * @param userId      the caller
     * @return the snapshot
     */
    @Override
    public BatchSnapshot snapshot(final Collection<UUID> hearingIds, final LocalDate hearingDate,
                                  final UUID userId) {
        return Objects.requireNonNull(snapshotTransaction.execute(status -> {
            final Set<UUID> inFlight = inFlight(hearingIds);
            final Set<UUID> sharedByBulk = sharedByBulk(hearingIds, hearingDate);
            final Set<UUID> labelled = failedToShare(hearingIds);
            final Map<UUID, Integer> versions = draftVersions.versionsWritten(hearingIds, hearingDate);
            return new BatchSnapshot(inFlight, sharedByBulk, labelled, versions, inFlightCountFor(userId));
        }), "snapshot");
    }

    /**
     * Which of the hearings are in flight in any batch.
     *
     * @param hearingIds the hearings
     * @return those in flight
     */
    @Override
    public Set<UUID> inFlight(final Collection<UUID> hearingIds) {
        final Set<UUID> result = new HashSet<>();
        if (!hearingIds.isEmpty()) {
            result.addAll(jdbcClient.sql("""
                            SELECT DISTINCT hearing_id FROM bulk_resulting_hearing
                            WHERE hearing_id IN (:hearingIds) AND status IN (:statuses)
                            """)
                    .param(HEARING_IDS, hearingIds)
                    .param(STATUSES, LabelStatuses.IN_FLIGHT)
                    .query(UUID.class)
                    .list());
        }
        return result;
    }

    /**
     * Which of the hearings bulk shared for the hearing date.
     *
     * @param hearingIds  the hearings
     * @param hearingDate the searched hearing date
     * @return those shared by bulk
     */
    @Override
    public Set<UUID> sharedByBulk(final Collection<UUID> hearingIds, final LocalDate hearingDate) {
        final Set<UUID> result = new HashSet<>();
        if (!hearingIds.isEmpty()) {
            result.addAll(jdbcClient.sql("""
                            SELECT DISTINCT h.hearing_id
                            FROM bulk_resulting_hearing h
                            JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                            WHERE h.hearing_id IN (:hearingIds) AND b.hearing_day = :hearingDate
                              AND h.status IN (:statuses)
                            """)
                    .param(HEARING_IDS, hearingIds)
                    .param("hearingDate", hearingDate)
                    .param(STATUSES, LabelStatuses.SHARED_BY_BULK)
                    .query(UUID.class)
                    .list());
        }
        return result;
    }

    /**
     * Which of the hearings' latest bulk attempt did not share.
     *
     * @param hearingIds the hearings
     * @return those to label "Failed to share"
     */
    private Set<UUID> failedToShare(final Collection<UUID> hearingIds) {
        final Set<UUID> result = new HashSet<>();
        if (!hearingIds.isEmpty()) {
            result.addAll(jdbcClient.sql("""
                            SELECT latest.hearing_id FROM (
                                SELECT DISTINCT ON (h.hearing_id) h.hearing_id, h.status
                                FROM bulk_resulting_hearing h
                                JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                                WHERE h.hearing_id IN (:hearingIds) AND h.status <> :ignored
                                ORDER BY h.hearing_id, b.created_at DESC, b.bulk_id DESC
                            ) latest
                            WHERE latest.status IN (:statuses)
                            """)
                    .param(HEARING_IDS, hearingIds)
                    .param("ignored", LabelStatuses.IGNORED_FOR_LABEL)
                    .param(STATUSES, LabelStatuses.FAILED_TO_SHARE)
                    .query(UUID.class)
                    .list());
        }
        return result;
    }

    /**
     * How many hearings the user has in flight.
     *
     * @param userId the user's id
     * @return the count
     */
    private int inFlightCountFor(final UUID userId) {
        return jdbcClient.sql("""
                        SELECT count(*) FROM bulk_resulting_hearing h
                        JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
                        WHERE b.created_by = :userId AND h.status IN (:statuses)
                        """)
                .param("userId", userId)
                .param(STATUSES, LabelStatuses.IN_FLIGHT)
                .query(Integer.class)
                .single();
    }
}

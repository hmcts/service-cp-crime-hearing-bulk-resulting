package uk.gov.hmcts.cp.bulkresulting.batch;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchSnapshot;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkDraftVersions;

/**
 * The batch snapshot against a real, Flyway-migrated Postgres: one read-only {@code REPEATABLE READ}
 * transaction, so a batch committed while it runs is in none of what it returns.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class BatchStateRepositoryIT {

    private static final UUID USER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID OTHER_USER = UUID.fromString("88888888-8888-4888-8888-888888888888");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final OffsetDateTime EARLIER = OffsetDateTime.of(2026, 12, 1, 9, 0, 0, 0, ZoneOffset.UTC);
    private static final UUID IN_FLIGHT = hearing(1);
    private static final UUID SHARED = hearing(2);
    private static final UUID FAILED = hearing(3);
    private static final UUID PLAIN = hearing(4);
    private static final UUID TAKEN_LATE = hearing(5);
    private static final UUID SHARED_LATE = hearing(6);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void emptyStore() {
        jdbcClient.sql("DELETE FROM bulk_resulting_hearing").update();
        jdbcClient.sql("DELETE FROM bulk_resulting").update();
        jdbcClient.sql("DELETE FROM bulk_draft_owner").update();
    }

    @Nested
    @DisplayName("The snapshot")
    class Snapshot {

        @Test
        void snapshot_should_read_in_flight_shared_labelled_the_versions_and_the_callers_count() {
            final UUID batch = batch(USER, DAY);
            row(batch, IN_FLIGHT, "PENDING");
            row(batch, SHARED, "SUCCESS");
            row(batch, FAILED, "TECHNICAL_FAILURE");
            row(batch(OTHER_USER, DAY), hearing(9), "IN_PROGRESS");
            final List<Collection<UUID>> asked = new ArrayList<>();
            final BulkDraftVersions versions = (ids, day) -> {
                asked.add(List.copyOf(ids));
                return Map.of(PLAIN, 2);
            };

            final BatchSnapshot snapshot = repository(versions).snapshot(List.of(IN_FLIGHT, SHARED, FAILED, PLAIN),
                    DAY, USER);

            assertThat(snapshot.inFlight()).containsExactly(IN_FLIGHT);
            assertThat(snapshot.sharedByBulk()).containsExactly(SHARED);
            assertThat(snapshot.labelled()).containsExactly(FAILED);
            assertThat(snapshot.versionsWritten()).containsExactlyEntriesOf(Map.of(PLAIN, 2));
            assertThat(snapshot.inFlightCount()).isEqualTo(1);
            assertThat(asked).containsExactly(List.of(IN_FLIGHT, SHARED, FAILED, PLAIN));
        }

        @Test
        void snapshot_should_read_in_one_read_only_repeatable_read_transaction() {
            final List<String> seen = new ArrayList<>();
            final BulkDraftVersions versions = (ids, day) -> {
                seen.add(String.valueOf(TransactionSynchronizationManager.isActualTransactionActive()));
                seen.add(jdbcClient.sql("SELECT current_setting('transaction_isolation')").query(String.class)
                        .single());
                seen.add(jdbcClient.sql("SELECT current_setting('transaction_read_only')").query(String.class)
                        .single());
                return Map.of();
            };

            repository(versions).snapshot(List.of(PLAIN), DAY, USER);

            assertThat(seen).containsExactly("true", "repeatable read", "on");
        }

        @Test
        void snapshot_should_not_see_a_batch_committed_while_it_runs() {
            row(batch(USER, DAY), IN_FLIGHT, "PENDING");
            final List<Boolean> committed = new ArrayList<>();
            // Runs inside the snapshot, after its first read: another connection commits a batch.
            final BulkDraftVersions versions = (ids, day) -> {
                commitElsewhere();
                committed.add(true);
                return Map.of();
            };

            final BatchSnapshot snapshot = repository(versions).snapshot(
                    List.of(IN_FLIGHT, TAKEN_LATE, SHARED_LATE), DAY, USER);

            assertThat(committed).containsExactly(true);
            assertThat(snapshot.inFlight()).containsExactly(IN_FLIGHT);
            assertThat(snapshot.sharedByBulk()).isEmpty();
            assertThat(snapshot.inFlightCount()).isEqualTo(1);
            assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing").query(Integer.class).single())
                    .isEqualTo(3);
        }

        @Test
        void snapshot_of_no_hearings_should_still_count_the_callers_in_flight_hearings() {
            row(batch(USER, DAY), IN_FLIGHT, "IN_PROGRESS");

            final BatchSnapshot snapshot = repository(new JdbcBulkDraftVersions(jdbcClient)).snapshot(List.of(), DAY, USER);

            assertThat(snapshot.inFlight()).isEmpty();
            assertThat(snapshot.versionsWritten()).isEmpty();
            assertThat(snapshot.inFlightCount()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("The ownership reader, inside the snapshot")
    class BulksDraftVersions {

        @Test
        void snapshot_should_read_the_versions_bulk_recorded_for_the_searched_day_only() {
            final UUID batch = batch(USER, DAY);
            owner(FAILED, DAY, 3, batch);
            owner(PLAIN, DAY.minusDays(1), 4, batch);
            owner(SHARED, DAY, 7, batch);

            final BatchSnapshot snapshot = repository(new JdbcBulkDraftVersions(jdbcClient))
                    .snapshot(List.of(FAILED, PLAIN, IN_FLIGHT), DAY, USER);

            assertThat(snapshot.versionsWritten()).containsExactlyInAnyOrderEntriesOf(Map.of(FAILED, 3));
        }

        @Test
        void snapshot_should_not_see_an_ownership_record_committed_after_it_began() {
            final UUID batch = batch(USER, DAY);
            final JdbcBulkDraftVersions reader = new JdbcBulkDraftVersions(jdbcClient);
            final List<Boolean> committed = new ArrayList<>();
            // Runs inside the snapshot, after its first reads: another connection commits a record.
            final BulkDraftVersions versions = (ids, day) -> {
                commitOwnerElsewhere(FAILED, DAY, 3, batch);
                committed.add(true);
                return reader.versionsWritten(ids, day);
            };

            final BatchSnapshot snapshot = repository(versions).snapshot(List.of(FAILED), DAY, USER);

            assertThat(committed).containsExactly(true);
            assertThat(snapshot.versionsWritten()).isEmpty();
            assertThat(reader.versionsWritten(List.of(FAILED), DAY)).containsExactlyEntriesOf(Map.of(FAILED, 3));
        }

        @Test
        void snapshot_of_no_hearings_should_read_no_versions() {
            owner(FAILED, DAY, 3, UUID.randomUUID());

            final BatchSnapshot snapshot = repository(new JdbcBulkDraftVersions(jdbcClient))
                    .snapshot(List.of(), DAY, USER);

            assertThat(snapshot.versionsWritten()).isEmpty();
        }
    }

    private void owner(final UUID hearingId, final LocalDate day, final int version, final UUID bulkId) {
        jdbcClient.sql("""
                        INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
                        VALUES (:h, :d, :v, :b)
                        """)
                .param("h", hearingId)
                .param("d", day)
                .param("v", version)
                .param("b", bulkId)
                .update();
    }

    private BatchStateRepository repository(final BulkDraftVersions versions) {
        return new BatchStateRepository(jdbcClient, new TransactionTemplate(transactionManager), versions);
    }

    private void commitElsewhere() {
        final UUID bulkId = UUID.randomUUID();
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement insertBatch = connection.prepareStatement("""
                    INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                hearing_date, template, status, template_validation_mode)
                    VALUES (?, ?, 'hash', '11111111-1111-4111-8111-111111111111', ?, ?, '[]'::jsonb, 'IN_PROGRESS',
                            'enforce')
                    """);
                 PreparedStatement insertRow = connection.prepareStatement(
                         "INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status) VALUES (?, ?, ?)")) {
                insertBatch.setObject(1, bulkId);
                insertBatch.setObject(2, USER);
                insertBatch.setObject(3, DAY);
                insertBatch.setObject(4, DAY);
                insertBatch.executeUpdate();
                insertRow.setObject(1, bulkId);
                insertRow.setObject(2, TAKEN_LATE);
                insertRow.setString(3, "PENDING");
                insertRow.executeUpdate();
                insertRow.setObject(1, bulkId);
                insertRow.setObject(2, SHARED_LATE);
                insertRow.setString(3, "SUCCESS");
                insertRow.executeUpdate();
            }
            connection.commit();
        } catch (final SQLException failure) {
            throw new IllegalStateException("could not commit the concurrent batch", failure);
        }
    }

    private void commitOwnerElsewhere(final UUID hearingId, final LocalDate day, final int version,
                                      final UUID bulkId) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement insert = connection.prepareStatement("""
                     INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
                     VALUES (?, ?, ?, ?)
                     """)) {
            connection.setAutoCommit(false);
            insert.setObject(1, hearingId);
            insert.setObject(2, day);
            insert.setInt(3, version);
            insert.setObject(4, bulkId);
            insert.executeUpdate();
            connection.commit();
        } catch (final SQLException failure) {
            throw new IllegalStateException("could not commit the concurrent ownership record", failure);
        }
    }

    private UUID batch(final UUID createdBy, final LocalDate hearingDay) {
        final UUID bulkId = UUID.randomUUID();
        jdbcClient.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, created_at, request_hash, court_centre_id,
                                                    hearing_day, hearing_date, template, status,
                                                    template_validation_mode)
                        VALUES (:bulkId, :createdBy, :createdAt, 'hash', '11111111-1111-4111-8111-111111111111',
                                :hearingDay, :hearingDay, '[]'::jsonb, 'IN_PROGRESS', 'enforce')
                        """)
                .param("bulkId", bulkId)
                .param("createdBy", createdBy)
                .param("createdAt", EARLIER)
                .param("hearingDay", hearingDay)
                .update();
        return bulkId;
    }

    private void row(final UUID bulkId, final UUID hearingId, final String status) {
        jdbcClient.sql("INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status) VALUES (:b, :h, :s)")
                .param("b", bulkId)
                .param("h", hearingId)
                .param("s", status)
                .update();
    }

    private static UUID hearing(final int number) {
        return UUID.fromString(String.format("33333333-3333-4333-8333-%012d", number));
    }
}

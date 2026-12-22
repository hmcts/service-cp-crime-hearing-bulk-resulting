package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcBatchStore;
import uk.gov.hmcts.cp.bulkresulting.search.BoundedParallel;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchStoreUnavailableException;
import uk.gov.hmcts.cp.bulkresulting.submit.BulkIdReusedException;
import uk.gov.hmcts.cp.bulkresulting.submit.HearingFacts;
import uk.gov.hmcts.cp.bulkresulting.submit.ListedHearings;
import uk.gov.hmcts.cp.bulkresulting.submit.NoHearingsTakenException;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.StoredBatchSubmissionService;
import uk.gov.hmcts.cp.bulkresulting.submit.Submission;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitResult;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitterProfile;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BulkListings;
import uk.gov.hmcts.cp.bulkresulting.submit.port.CourtCentres;
import uk.gov.hmcts.cp.bulkresulting.submit.port.Hearings;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitObserver;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitterProfiles;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateChecker;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;

/**
 * The take under concurrency and failure (003 plan, Taking the hearings and Uncertain commit; plan rows
 * US4 3 / SC-003 and Take bounds), against a real, Flyway-migrated Postgres. Each submit goes through
 * {@link StoredBatchSubmissionService} with the real {@link JdbcBatchStore}; the Common Platform reads
 * are stubbed to confirm every hearing at the court on the date, so only the store decides. A refusal's
 * HTTP answer is the problem handler's mapping of the exception thrown: {@link BatchStoreUnavailableException}
 * is 503 {@code DEPENDENCY_UNAVAILABLE}, {@link BulkIdReusedException} 409 {@code BULK_ID_REUSED} and
 * {@link NoHearingsTakenException} 409 {@code NO_HEARINGS_TAKEN}.
 *
 * <p>The store test hook ({@link JdbcBatchStore.Hooks}) fails the take's connection before or after
 * {@code COMMIT}, fails the read back, and finishes or restores a holder between the take's insert and
 * its holder read. A holder's rows and another user's batch are written on a connection of their own,
 * outside the take's transaction. Every fixture is synthetic.</p>
 */
@Testcontainers
@SpringBootTest
@DisplayName("The take under concurrency and failure (US4 3, SC-003, take bounds, uncertain commit)")
class BatchTakeConcurrencyIT {

    private static final UUID USER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID OTHER_USER = UUID.fromString("88888888-8888-4888-8888-888888888888");
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final UUID HOLDER = UUID.fromString("b3000000-0000-4000-8000-00000000000f");
    private static final UUID H1 = hearing(1);
    private static final UUID H2 = hearing(2);
    private static final int BATCH = 100;
    private static final int SUBMITTERS = 3;
    private static final int FIRST_PASS = 1;
    private static final int MAX_PASSES = 5;
    private static final String LOST_MESSAGE = "connection lost before the COMMIT was acknowledged";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @Autowired
    private JdbcClient jdbcClient;
    @Autowired
    private PlatformTransactionManager transactionManager;

    /** Writes outside the take's transaction: its own data source, so never the take's bound connection. */
    private JdbcClient side;
    private final Faults faults = new Faults();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    /**
     * The store test hook, each point set by the test that needs it.
     */
    private static final class Faults implements JdbcBatchStore.Hooks {

        private volatile IntConsumer passHook;
        private volatile Consumer<UUID> conflictHook;
        private volatile Runnable beforeCommitHook;
        private volatile Runnable afterCommitHook;
        private volatile Runnable readBackHook;

        Faults() {
            clear();
        }

        @Override
        public void beforePass(final int number) {
            passHook.accept(number);
        }

        @Override
        public void onConflict(final UUID hearingId) {
            conflictHook.accept(hearingId);
        }

        @Override
        public void beforeCommit() {
            beforeCommitHook.run();
        }

        @Override
        public void afterCommit() {
            afterCommitHook.run();
        }

        @Override
        public void beforeReadBack() {
            readBackHook.run();
        }

        void clear() {
            passHook = number -> {};
            conflictHook = hearingId -> {};
            beforeCommitHook = () -> {};
            afterCommitHook = () -> {};
            readBackHook = () -> {};
        }
    }

    @BeforeEach
    void reset() {
        side = JdbcClient.create(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()));
        faults.clear();
        side.sql("DELETE FROM bulk_resulting_hearing").update();
        side.sql("DELETE FROM bulk_resulting").update();
    }

    @AfterEach
    void stopExecutor() {
        executor.close();
    }

    // ---------------------------------------------------------------- fixtures

    private static UUID hearing(final int n) {
        return UUID.fromString("aaaaaaaa-0000-4000-8000-%012d".formatted(n));
    }

    private static UUID caseOf(final UUID hearingId) {
        return UUID.fromString("cccccccc" + hearingId.toString().substring(8));
    }

    private static List<UUID> hearings(final int count) {
        return IntStream.rangeClosed(1, count).mapToObj(BatchTakeConcurrencyIT::hearing).toList();
    }

    private static Submission submission(final UUID bulkId, final List<UUID> hearingIds) {
        return new Submission(bulkId, COURT, DAY, hearingIds, List.of(new TemplateLine(
                UUID.fromString("44444444-4444-4444-8444-444444444441"), List.of(),
                UUID.fromString("22222222-2222-4222-8222-222222222222"), "WDN", "Withdrawn", ResultLevel.OFFENCE,
                "F", null, null, List.of())), AttendanceType.NOT_PRESENT);
    }

    private JdbcBatchStore store(final String lockTimeout, final JdbcBatchStore.Hooks hooks) {
        return new JdbcBatchStore(jdbcClient, new TransactionTemplate(transactionManager),
                new JdbcBatchStore.Timeouts(lockTimeout, "5s", "5s"), new JdbcBatchStore.ReadTimeouts("5s", "5s"),
                hooks);
    }

    /** The submit, every Common Platform read confirming each requested hearing at the court on the date. */
    private StoredBatchSubmissionService service(final JdbcBatchStore store, final List<UUID> listed) {
        final SubmitterProfiles profiles = mock(SubmitterProfiles.class);
        when(profiles.profile(any())).thenAnswer(call -> new SubmitterProfile(
                UUID.fromString(call.<CallerContext>getArgument(0).userId()), "Synthetic", "Clerk"));
        final CourtCentres courts = mock(CourtCentres.class);
        when(courts.ouCode(any(), any())).thenReturn(Optional.of("B01ZZ00"));
        final Hearings hearingReads = mock(Hearings.class);
        when(hearingReads.hearing(any(), any())).thenAnswer(call -> {
            final UUID hearingId = call.getArgument(0);
            return Optional.of(new HearingFacts(hearingId, COURT, List.of(DAY), List.of(caseOf(hearingId)), Set.of()));
        });
        final BulkBusinessTypes businessTypes = mock(BulkBusinessTypes.class);
        when(businessTypes.current(any())).thenReturn(Set.of("ENF"));
        final BulkListings listings = mock(BulkListings.class);
        when(listings.listed(any(), any(), any(), any())).thenReturn(new ListedHearings(Set.copyOf(listed), false));
        return new StoredBatchSubmissionService(
                new StoredBatchSubmissionService.Reads(profiles, courts, hearingReads, businessTypes, listings), store,
                mock(TemplateChecker.class), new BoundedParallel(executor, 10),
                new StoredBatchSubmissionService.Settings(BATCH, TemplateValidationMode.ENFORCE),
                mock(SubmitObserver.class));
    }

    private static CallerContext caller(final UUID user) {
        return new CallerContext(user.toString(), Optional.empty());
    }

    /** Submits, answering the 202 or the refusal thrown. */
    // Catches every refusal only to judge it as the answer the submit gave.
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private static Object answer(final Callable<SubmitResult.Accepted> submit) {
        try {
            return submit.call();
        } catch (final Exception refusal) {
            return refusal;
        }
    }

    /** Starts every submit at once and waits for each answer. */
    private List<Object> together(final List<Callable<SubmitResult.Accepted>> submits) throws Exception {
        final CountDownLatch start = new CountDownLatch(1);
        final List<Future<Object>> futures = new ArrayList<>();
        try (ExecutorService submitters = Executors.newVirtualThreadPerTaskExecutor()) {
            for (final Callable<SubmitResult.Accepted> submit : submits) {
                futures.add(submitters.submit(() -> {
                    start.await();
                    return answer(submit);
                }));
            }
            start.countDown();
            final List<Object> answers = new ArrayList<>();
            for (final Future<Object> future : futures) {
                answers.add(future.get());
            }
            return answers;
        }
    }

    /** A batch of another submit holding the hearing: IN_PROGRESS, its row PENDING. */
    private void holding(final UUID hearingId) {
        side.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, template_validation_mode, status,
                                                    hearing_count)
                        VALUES (:b, :u, 'holder', :court, :day, :day, '[]', 'enforce', 'IN_PROGRESS', 1)
                        ON CONFLICT (bulk_id) DO NOTHING""")
                .param("b", HOLDER).param("u", OTHER_USER).param("court", COURT).param("day", DAY).update();
        side.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, next_attempt_at)
                        VALUES (:b, :h, 'PENDING', now())""")
                .param("b", HOLDER).param("h", hearingId).update();
    }

    /** The holder's row moved to a final status (or back in flight), committed at once. */
    private void holderRow(final UUID hearingId, final String status) {
        side.sql("UPDATE bulk_resulting_hearing SET status = :s WHERE bulk_id = :b AND hearing_id = :h")
                .param("s", status).param("b", HOLDER).param("h", hearingId).update();
    }

    /** Another user's batch under the {@code bulkId}, committed. */
    private void anotherUsersBatch(final UUID bulkId) {
        side.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, template_validation_mode, status,
                                                    hearing_count)
                        VALUES (:b, :u, 'other content', :court, :day, :day, '[]', 'enforce', 'IN_PROGRESS', 0)""")
                .param("b", bulkId).param("u", OTHER_USER).param("court", COURT).param("day", DAY).update();
    }

    /** Ends the take's own connection from outside, waiting until its backend has gone. */
    private void endTheTakesConnection() {
        final int pid = jdbcClient.sql("SELECT pg_backend_pid()").query(Integer.class).single();
        side.sql("SELECT pg_terminate_backend(:pid, 5000)").param("pid", pid).query(Boolean.class).single();
    }

    private int batches(final UUID bulkId) {
        return side.sql("SELECT count(*) FROM bulk_resulting WHERE bulk_id = :b").param("b", bulkId)
                .query(Integer.class).single();
    }

    private int rows(final UUID bulkId) {
        return side.sql("SELECT count(*) FROM bulk_resulting_hearing WHERE bulk_id = :b").param("b", bulkId)
                .query(Integer.class).single();
    }

    private List<String> rowStatuses(final UUID bulkId, final UUID hearingId) {
        return side.sql("""
                        SELECT status || ':' || COALESCE(taken_by_bulk_id::text, '-') FROM bulk_resulting_hearing
                        WHERE bulk_id = :b AND hearing_id = :h""")
                .param("b", bulkId).param("h", hearingId).query(String.class).list();
    }

    /** A take of another instance, its {@code INSERT} of the batch waiting on a conflicting {@code bulk_id}. */
    private boolean aTakeWaitsOnTheBulkId() {
        return side.sql("""
                        SELECT count(*) FROM pg_stat_activity
                        WHERE wait_event_type = 'Lock' AND query LIKE 'INSERT INTO bulk_resulting (%'""")
                .query(Integer.class).single() == 1;
    }

    /**
     * A take whose {@code COMMIT} reaches the server and waits there, on an advisory lock this fixture
     * holds, past the take's 1 s socket timeout: the store sees the acknowledgement lost and reads the
     * batch back before the commit lands, which it does once {@link #land()} lets the lock go. A deferred
     * constraint trigger on {@code bulk_resulting}, dropped again on close, takes the lock at commit.
     */
    private final class LateCommit implements AutoCloseable {

        private final SingleConnectionDataSource holderSource = new SingleConnectionDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), true);
        private final JdbcClient holder = JdbcClient.create(holderSource);

        LateCommit() {
            side.sql("""
                    CREATE OR REPLACE FUNCTION late_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        PERFORM pg_advisory_xact_lock(4242);
                        RETURN NULL;
                    END $$""").update();
            side.sql("""
                    CREATE CONSTRAINT TRIGGER late_commit AFTER INSERT ON bulk_resulting
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION late_commit()""").update();
            holder.sql("SELECT pg_advisory_lock(4242)").query((rs, rowNum) -> rowNum).list();
        }

        /** The store whose take's {@code COMMIT} waits for {@link #land()}: socket timeout 1 s, take bounds 10 s. */
        JdbcBatchStore store() {
            final DriverManagerDataSource late = new DriverManagerDataSource(POSTGRES.getJdbcUrl(),
                    POSTGRES.getUsername(), POSTGRES.getPassword());
            final Properties properties = new Properties();
            properties.setProperty("socketTimeout", "1");
            late.setConnectionProperties(properties);
            return new JdbcBatchStore(JdbcClient.create(late),
                    new TransactionTemplate(new DataSourceTransactionManager(late)),
                    new JdbcBatchStore.Timeouts("10s", "10s", "10s"), new JdbcBatchStore.ReadTimeouts("5s", "5s"),
                    JdbcBatchStore.Hooks.NONE);
        }

        /** Lets the waiting {@code COMMIT} complete. */
        void land() {
            holder.sql("SELECT pg_advisory_unlock(4242)").query((rs, rowNum) -> rowNum).list();
        }

        @Override
        public void close() {
            holderSource.destroy();
            side.sql("DROP TRIGGER IF EXISTS late_commit ON bulk_resulting").update();
            side.sql("DROP FUNCTION IF EXISTS late_commit()").update();
        }
    }

    private static DataAccessResourceFailureException lost() {
        return new DataAccessResourceFailureException(LOST_MESSAGE);
    }

    // ---------------------------------------------------------------- US4 3, SC-003

    @Nested
    @DisplayName("Simultaneous submits (US4 3, SC-003)")
    class Simultaneous {

        @RepeatedTest(3)
        @DisplayName("Three submits of the same 100 hearings take each hearing once; taken + not taken = 100 each")
        void three_submits_of_the_same_100_hearings_should_take_each_hearing_once() throws Exception {
            final List<UUID> ids = hearings(BATCH);
            final StoredBatchSubmissionService service = service(store("2s", JdbcBatchStore.Hooks.NONE), ids);
            final List<UUID> bulkIds = IntStream.range(0, SUBMITTERS).mapToObj(n -> UUID.randomUUID()).toList();

            final List<Object> answers = together(bulkIds.stream()
                    .<Callable<SubmitResult.Accepted>>map(bulkId -> () -> service.submit(caller(USER),
                            submission(bulkId, ids)))
                    .toList());

            int taken = 0;
            for (int n = 0; n < SUBMITTERS; n++) {
                final Object answer = answers.get(n);
                final UUID bulkId = bulkIds.get(n);
                assertThat(answer).isInstanceOfAny(SubmitResult.Accepted.class, NoHearingsTakenException.class);
                if (answer instanceof SubmitResult.Accepted accepted) {
                    assertThat(accepted.takenCount() + accepted.notTakenHearingIds().size()).isEqualTo(BATCH);
                    taken += accepted.takenCount();
                } else {
                    assertThat(((NoHearingsTakenException) answer).getHearingIds()).hasSize(BATCH);
                }
                assertThat(side.sql("""
                                SELECT count(*) FILTER (WHERE status = 'PENDING') + count(*) FILTER (WHERE status = 'NOT_TAKEN')
                                FROM bulk_resulting_hearing WHERE bulk_id = :b""")
                        .param("b", bulkId).query(Integer.class).single()).isEqualTo(BATCH);
                assertThat(rows(bulkId)).isEqualTo(BATCH);
            }
            assertThat(taken).isEqualTo(BATCH);
            assertThat(side.sql("SELECT count(*) FROM bulk_resulting_hearing WHERE status = 'PENDING'")
                    .query(Integer.class).single()).isEqualTo(BATCH);
            assertThat(side.sql("SELECT count(DISTINCT hearing_id) FROM bulk_resulting_hearing WHERE status = 'PENDING'")
                    .query(Integer.class).single()).isEqualTo(BATCH);
            assertThat(side.sql("""
                            SELECT count(*) FROM bulk_resulting_hearing n
                            WHERE n.status = 'NOT_TAKEN' AND NOT EXISTS (
                                SELECT 1 FROM bulk_resulting_hearing t WHERE t.bulk_id = n.taken_by_bulk_id
                                AND t.hearing_id = n.hearing_id AND t.status = 'PENDING')""")
                    .query(Integer.class).single()).as("every NOT_TAKEN row names the batch that took it").isZero();
        }

        @Test
        @DisplayName("Simultaneous submits under one bulkId make one batch; only its submitter's content replays")
        void simultaneous_submits_under_one_bulk_id_should_make_one_batch() throws Exception {
            final List<UUID> ids = hearings(BATCH);
            final StoredBatchSubmissionService service = service(store("2s", JdbcBatchStore.Hooks.NONE), ids);
            final UUID bulkId = UUID.randomUUID();
            final Callable<SubmitResult.Accepted> mine = () -> service.submit(caller(USER), submission(bulkId, ids));
            final Callable<SubmitResult.Accepted> theirs = () -> service.submit(caller(OTHER_USER),
                    submission(bulkId, ids));

            final List<Object> answers = together(List.of(mine, mine, mine, theirs));

            assertThat(batches(bulkId)).isOne();
            assertThat(rows(bulkId)).isEqualTo(BATCH);
            final UUID owner = side.sql("SELECT created_by FROM bulk_resulting WHERE bulk_id = :b").param("b", bulkId)
                    .query(UUID.class).single();
            final List<Object> owners = owner.equals(USER) ? answers.subList(0, 3) : answers.subList(3, 4);
            final List<Object> others = owner.equals(USER) ? answers.subList(3, 4) : answers.subList(0, 3);
            assertThat(owners).allSatisfy(answer -> assertThat(answer)
                    .isEqualTo(new SubmitResult.Accepted(bulkId, BATCH, List.of())));
            assertThat(others).allSatisfy(answer -> assertThat(answer).isInstanceOf(BulkIdReusedException.class));
        }
    }

    // ---------------------------------------------------------------- holder finishing, passes, lock_timeout

    @Nested
    @DisplayName("The holder, the passes and lock_timeout (take bounds)")
    class Bounds {

        @Test
        @DisplayName("A holder finishing between the insert and the holder read: the hearing is taken, never NOT_TAKEN too")
        void a_holder_finishing_mid_submit_should_have_its_hearing_taken() {
            holding(H1);
            faults.conflictHook = hearingId -> holderRow(hearingId, "SUCCESS");
            final UUID bulkId = UUID.randomUUID();

            final Object answer = answer(() -> service(store("2s", faults), List.of(H1, H2))
                    .submit(caller(USER), submission(bulkId, List.of(H1, H2))));

            assertThat(answer).isEqualTo(new SubmitResult.Accepted(bulkId, 2, List.of()));
            assertThat(rowStatuses(bulkId, H1)).containsExactly("PENDING:-");
        }

        @Test
        @DisplayName("A holder still in flight: the hearing is NOT_TAKEN naming it, never taken too")
        void a_holder_still_in_flight_should_leave_the_hearing_not_taken() {
            holding(H1);
            final UUID bulkId = UUID.randomUUID();

            final Object answer = answer(() -> service(store("2s", faults), List.of(H1, H2))
                    .submit(caller(USER), submission(bulkId, List.of(H1, H2))));

            assertThat(answer).isEqualTo(new SubmitResult.Accepted(bulkId, 1, List.of(H1)));
            assertThat(rowStatuses(bulkId, H1)).containsExactly("NOT_TAKEN:" + HOLDER);
        }

        @RepeatedTest(10)
        @DisplayName("A holder finishing while the take runs: taken or NOT_TAKEN, never both, and the answer agrees")
        void a_holder_finishing_while_the_take_runs_should_leave_one_row_that_the_answer_agrees_with()
                throws Exception {
            holding(H1);
            final UUID bulkId = UUID.randomUUID();
            final StoredBatchSubmissionService service = service(store("2s", JdbcBatchStore.Hooks.NONE),
                    List.of(H1, H2));

            final List<Object> answers = together(List.of(
                    () -> service.submit(caller(USER), submission(bulkId, List.of(H1, H2))),
                    () -> {
                        holderRow(H1, "SUCCESS");
                        return null;
                    }));

            final List<String> row = rowStatuses(bulkId, H1);
            assertThat(row).hasSize(1).first().isIn("PENDING:-", "NOT_TAKEN:" + HOLDER);
            final SubmitResult.Accepted accepted = (SubmitResult.Accepted) answers.get(0);
            assertThat(accepted.notTakenHearingIds().contains(H1)).isEqualTo(row.get(0).startsWith("NOT_TAKEN"));
            assertThat(accepted.takenCount() + accepted.notTakenHearingIds().size()).isEqualTo(2);
        }

        @Test
        @DisplayName("A take still unsettled after 5 passes answers 503 and writes nothing")
        void a_take_unsettled_after_five_passes_should_be_unavailable_and_write_nothing() {
            holding(H1);
            final AtomicInteger passes = new AtomicInteger();
            faults.passHook = number -> {
                passes.set(number);
                if (number > FIRST_PASS) {
                    holderRow(H1, "PENDING");
                }
            };
            faults.conflictHook = hearingId -> holderRow(hearingId, "SUCCESS");
            final UUID bulkId = UUID.randomUUID();

            final Object answer = answer(() -> service(store("2s", faults), List.of(H1, H2))
                    .submit(caller(USER), submission(bulkId, List.of(H1, H2))));

            assertThat(answer).isInstanceOf(BatchStoreUnavailableException.class);
            assertThat(passes).hasValue(MAX_PASSES);
            assertThat(batches(bulkId)).isZero();
            assertThat(rows(bulkId)).isZero();
        }

        @Test
        @DisplayName("A holder transaction kept open past lock_timeout: 503 and nothing written")
        void a_holder_transaction_kept_open_past_lock_timeout_should_be_unavailable_and_write_nothing()
                throws Exception {
            final UUID bulkId = UUID.randomUUID();
            final DataSource holderSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword());
            final TransactionTemplate holderTransaction = new TransactionTemplate(
                    new DataSourceTransactionManager(holderSource));
            final CountDownLatch held = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(1);
            final Future<?> holder = executor.submit(() -> holderTransaction.executeWithoutResult(status -> {
                final JdbcClient inHolder = JdbcClient.create(holderSource);
                inHolder.sql("""
                                INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id,
                                                            hearing_day, hearing_date, template,
                                                            template_validation_mode, status, hearing_count)
                                VALUES (:b, :u, 'holder', :court, :day, :day, '[]', 'enforce', 'IN_PROGRESS', 1)""")
                        .param("b", HOLDER).param("u", OTHER_USER).param("court", COURT).param("day", DAY).update();
                inHolder.sql("""
                                INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, next_attempt_at)
                                VALUES (:b, :h, 'PENDING', now())""")
                        .param("b", HOLDER).param("h", H1).update();
                held.countDown();
                awaitQuietly(done);
                status.setRollbackOnly();
            }));
            held.await();
            final long started = System.nanoTime();

            final Object answer;
            try {
                answer = answer(() -> service(store("300ms", faults), List.of(H1, H2))
                        .submit(caller(USER), submission(bulkId, List.of(H2, H1))));
            } finally {
                done.countDown();
                holder.get();
            }

            assertThat(answer).isInstanceOf(BatchStoreUnavailableException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4));
            assertThat(batches(bulkId)).isZero();
            assertThat(rows(bulkId)).isZero();
        }
    }

    // ---------------------------------------------------------------- uncertain commit

    @Nested
    @DisplayName("Uncertain commit: read back by bulkId on a fresh connection (003 plan)")
    class UncertainCommit {

        @Test
        @DisplayName("COMMIT done but not acknowledged: the recorded 202, read back, as a replay")
        void a_lost_acknowledgement_should_answer_the_recorded_202() {
            faults.afterCommitHook = () -> {
                throw lost();
            };
            final UUID bulkId = UUID.randomUUID();
            holding(H2);

            final Object answer = answer(() -> service(store("2s", faults), List.of(H1, H2))
                    .submit(caller(USER), submission(bulkId, List.of(H1, H2))));

            assertThat(answer).isEqualTo(new SubmitResult.Accepted(bulkId, 1, List.of(H2)));
            assertThat(batches(bulkId)).isOne();
            assertThat(rows(bulkId)).isEqualTo(2);
        }

        @Test
        @DisplayName("COMMIT of a batch that took nothing, not acknowledged: the recorded 409 NO_HEARINGS_TAKEN")
        void a_lost_acknowledgement_of_a_refused_batch_should_answer_the_recorded_409() {
            faults.afterCommitHook = () -> {
                throw lost();
            };
            final UUID bulkId = UUID.randomUUID();
            holding(H1);

            final Object answer = answer(() -> service(store("2s", faults), List.of(H1))
                    .submit(caller(USER), submission(bulkId, List.of(H1))));

            assertThat(answer).isInstanceOfSatisfying(NoHearingsTakenException.class,
                    refused -> assertThat(refused.getHearingIds()).containsExactly(H1));
            assertThat(side.sql("SELECT status FROM bulk_resulting WHERE bulk_id = :b").param("b", bulkId)
                    .query(String.class).single()).isEqualTo("REFUSED");
        }

        @Test
        @DisplayName("Connection lost at COMMIT and another user's batch found under the bulkId: 409 BULK_ID_REUSED")
        void another_users_batch_found_on_read_back_should_answer_bulk_id_reused() {
            final UUID bulkId = UUID.randomUUID();
            faults.beforeCommitHook = () -> {
                endTheTakesConnection();
                anotherUsersBatch(bulkId);
            };

            final Object answer = answer(() -> service(store("2s", faults), List.of(H1, H2))
                    .submit(caller(USER), submission(bulkId, List.of(H1, H2))));

            assertThat(answer).isInstanceOf(BulkIdReusedException.class);
            assertThat(side.sql("SELECT created_by FROM bulk_resulting WHERE bulk_id = :b").param("b", bulkId)
                    .query(UUID.class).single()).isEqualTo(OTHER_USER);
            assertThat(rows(bulkId)).isZero();
        }

        @Test
        @DisplayName("Acknowledgement lost and the read back failing too: 503, then a resend replays the recorded 202")
        void a_failing_read_back_should_be_unavailable_and_a_resend_should_replay() {
            faults.afterCommitHook = () -> {
                throw lost();
            };
            faults.readBackHook = () -> {
                throw new DataAccessResourceFailureException("the read back could not reach the store");
            };
            final UUID bulkId = UUID.randomUUID();
            final StoredBatchSubmissionService service = service(store("2s", faults), List.of(H1, H2));

            final Object first = answer(() -> service.submit(caller(USER), submission(bulkId, List.of(H1, H2))));
            faults.clear();
            final Object resend = answer(() -> service.submit(caller(USER), submission(bulkId, List.of(H1, H2))));

            assertThat(first).isInstanceOf(BatchStoreUnavailableException.class);
            assertThat(resend).isEqualTo(new SubmitResult.Accepted(bulkId, 2, List.of()));
            assertThat(batches(bulkId)).isOne();
        }

        @Test
        @DisplayName("Read back before the unacknowledged COMMIT lands: 503, and a resend once it lands replays the 202")
        void a_read_back_before_the_commit_lands_should_be_unavailable_and_a_resend_after_it_should_replay() {
            final UUID bulkId = UUID.randomUUID();
            try (LateCommit late = new LateCommit()) {
                final Object first = answer(() -> service(late.store(), List.of(H1, H2))
                        .submit(caller(USER), submission(bulkId, List.of(H1, H2))));
                assertThat(batches(bulkId)).isZero();
                late.land();
                await().atMost(Duration.ofSeconds(10)).until(() -> batches(bulkId) == 1);

                final Object resend = answer(() -> service(store("2s", faults), List.of(H1, H2))
                        .submit(caller(USER), submission(bulkId, List.of(H1, H2))));

                assertThat(resend).isEqualTo(new SubmitResult.Accepted(bulkId, 2, List.of()));
                assertThat(batches(bulkId)).isOne();
                assertThat(rows(bulkId)).isEqualTo(2);
                assertThat(first).isInstanceOfSatisfying(BatchStoreUnavailableException.class,
                        unavailable -> assertThat(unavailable.getMessage()).contains("may still be recorded"));
            }
        }

        @Test
        @DisplayName("Resend while the unacknowledged COMMIT is still in flight: it waits on the bulkId, then replays")
        void a_resend_while_the_commit_is_in_flight_should_wait_on_the_bulk_id_and_replay() throws Exception {
            final UUID bulkId = UUID.randomUUID();
            try (LateCommit late = new LateCommit()) {
                final Object first = answer(() -> service(late.store(), List.of(H1, H2))
                        .submit(caller(USER), submission(bulkId, List.of(H1, H2))));
                final StoredBatchSubmissionService another = service(store("5s", faults), List.of(H1, H2));
                final Future<Object> resend = executor.submit(() -> answer(() -> another.submit(caller(USER),
                        submission(bulkId, List.of(H1, H2)))));
                await().atMost(Duration.ofSeconds(10)).until(BatchTakeConcurrencyIT.this::aTakeWaitsOnTheBulkId);
                late.land();

                assertThat(resend.get(10, TimeUnit.SECONDS)).isEqualTo(new SubmitResult.Accepted(bulkId, 2, List.of()));
                assertThat(batches(bulkId)).isOne();
                assertThat(rows(bulkId)).isEqualTo(2);
                assertThat(first).isInstanceOfSatisfying(BatchStoreUnavailableException.class,
                        unavailable -> assertThat(unavailable.getMessage()).contains("may still be recorded"));
            }
        }

        @Test
        @DisplayName("Connection lost before COMMIT: 503, nothing written, and a resend is taken afresh")
        void a_connection_lost_before_commit_should_be_unavailable_and_write_nothing() {
            faults.beforeCommitHook = BatchTakeConcurrencyIT.this::endTheTakesConnection;
            final UUID bulkId = UUID.randomUUID();
            final StoredBatchSubmissionService service = service(store("2s", faults), List.of(H1, H2));

            final Object first = answer(() -> service.submit(caller(USER), submission(bulkId, List.of(H1, H2))));

            assertThat(first).isInstanceOf(BatchStoreUnavailableException.class);
            assertThat(batches(bulkId)).isZero();
            assertThat(rows(bulkId)).isZero();

            faults.clear();
            final Object resend = answer(() -> service.submit(caller(USER), submission(bulkId, List.of(H1, H2))));

            assertThat(resend).isEqualTo(new SubmitResult.Accepted(bulkId, 2, List.of()));
        }

        @Test
        @DisplayName("A failure inside the take, before COMMIT: 503 and nothing written, with no read back")
        void a_failure_before_commit_should_be_unavailable_and_write_nothing_with_no_read_back() {
            final AtomicInteger readBacks = new AtomicInteger();
            faults.conflictHook = hearingId -> {
                throw lost();
            };
            faults.readBackHook = readBacks::incrementAndGet;
            holding(H2);
            final UUID bulkId = UUID.randomUUID();

            final Object answer = answer(() -> service(store("2s", faults), List.of(H1, H2))
                    .submit(caller(USER), submission(bulkId, List.of(H1, H2))));

            assertThat(answer).isInstanceOf(BatchStoreUnavailableException.class);
            assertThat(readBacks).hasValue(0);
            assertThat(batches(bulkId)).isZero();
            assertThat(rows(bulkId)).isZero();
        }
    }

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}

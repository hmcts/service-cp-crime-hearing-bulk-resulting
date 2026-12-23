package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.benmanes.caffeine.cache.Ticker;
import com.github.tomakehurst.wiremock.WireMockServer;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcBatches;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcDraftOwners;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcHearingRows;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcInflightSlots;
import uk.gov.hmcts.cp.bulkresulting.batch.OutcomeRollup;
import uk.gov.hmcts.cp.bulkresulting.cp.NotepadDefinitionsClient;
import uk.gov.hmcts.cp.bulkresulting.pipeline.AttendanceCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Backoff;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CallResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PermissionSweep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineWorker;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SaveCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SendWindow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.TemplatePass;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.UnreachableUnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.WaitAgainExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingCommands;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineInvariants;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 004 User Story 4 (scenarios 1 to 4; SC-003): the cap on hearings in flight and the order in which
 * waiting hearings take a slot, over three service instances against one PostgreSQL. Each instance is
 * its own row store, worker, template pass and poller with its own executor and cap; a restart with a
 * new cap is a new instance whose start-up makes sure of its slots ({@link JdbcInflightSlots}). Hearing's
 * reads and reference data are stubbed by WireMock; hearing's commands by a holding transport that
 * accepts each command, and can hold every command until released, so a sample can be taken while runs
 * are in progress. Outcomes are written slowly, a few per round, as 005 would write them (row
 * contract). Instances are coordinated by latches and rounds, never by sleeps; {@link PipelineInvariants}
 * is checked after every round and at every held moment. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.pipeline.dispatch=unguarded", "bulkresulting.pipeline.poll-interval=1h"})
class SlotsIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());

    private static final String QUERY = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String BULK_PERMISSION = """
            {"groups": [], "permissions": [{"object": "Bulk resulting for Enforcement", "action": "Home page link"}]}""";
    private static final UUID COURT_ONE = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID COURT_TWO = UUID.fromString("11111111-1111-4111-8111-222222222222");
    private static final UUID SUBMITTER_ONE = PipelineRows.USER;
    private static final UUID SUBMITTER_TWO = UUID.fromString("77777777-7777-4777-8777-888888888888");
    private static final UUID CASE = UUID.fromString("c0000000-0000-4000-8000-000000000001");
    private static final UUID OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    private static final Duration CONNECT = Duration.ofMillis(500);
    private static final Duration READ = Duration.ofSeconds(2);
    private static final Duration RESERVE = Duration.ofSeconds(1);
    private static final Duration IDLE = Duration.ofMillis(500);
    private static final Duration DEADLINE = Duration.ofSeconds(60);
    private static final Duration CLAIM = Duration.ofMinutes(2);
    private static final Duration SEND_WINDOW = Duration.ofSeconds(5);
    private static final Duration EVENT_WAIT = Duration.ofSeconds(60);
    private static final Backoff BACKOFF = new Backoff(List.of(Duration.ofSeconds(5), Duration.ofSeconds(10),
            Duration.ofSeconds(20), Duration.ofSeconds(40)), Duration.ofMinutes(2), Duration.ofMinutes(15));
    /** The slots V1 inserts, and the cap the service's own context starts with. */
    private static final int SEEDED_SLOTS = 10;
    private static final int MOST_ROUNDS = 1000;
    private static final long WAIT_SECONDS = 60;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ReadStep readStep;

    private final HoldingCommands commands = new HoldingCommands();
    private final List<Instance> started = new ArrayList<>();
    private final ExecutorService pollers = Executors.newFixedThreadPool(4);
    /** Each hearing's first claim, the one that took its slot, in the order the claims were made. */
    private final Map<UUID, Taker> takers = new ConcurrentHashMap<>();
    private final AtomicInteger claimOrder = new AtomicInteger();
    private final Object claimLock = new Object();
    /** One instant, read from the database once per test, that every due time and batch age is counted back from. */
    private OffsetDateTime base;

    @BeforeAll
    static void startWireMock() {
        WIREMOCK.start();
    }

    @AfterAll
    static void stopWireMock() {
        WIREMOCK.stop();
    }

    @DynamicPropertySource
    static void cpBaseUrl(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> Loopback.baseUrl(WIREMOCK));
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
        WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(okJson(BULK_PERMISSION)));
        WIREMOCK.stubFor(get(urlPathEqualTo(PipelineRows.DEFINITIONS_PATH)).willReturn(okJson(PipelineRows.DEFINITIONS)));
        WIREMOCK.stubFor(get(urlPathMatching(QUERY + "[0-9a-f-]{36}/" + PipelineRows.DAY + "/draft-result"))
                .willReturn(okJson("{\"targets\": []}")));
        PipelineRows.clear(jdbc);
        base = jdbc.sql("SELECT date_trunc('second', now())").query(OffsetDateTime.class).single();
        jdbc.sql("DELETE FROM bulk_inflight WHERE token_id > :seeded").param("seeded", SEEDED_SLOTS).update();
    }

    @AfterEach
    void stopInstances() throws InterruptedException {
        commands.releaseAll();
        pollers.shutdownNow();
        assertThat(pollers.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS)).as("pollers stopped").isTrue();
        for (final Instance instance : started) {
            instance.runs().shutdownNow();
            assertThat(instance.runs().awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS)).as("workers stopped").isTrue();
        }
    }

    // ---- scenarios ----

    @Test
    @DisplayName("Three instances, 100 due hearings, cap 10: never more than 10 in flight, each run once (scenario 1; SC-003)")
    void three_instances_should_hold_at_most_the_cap_and_run_every_hearing_once() throws Exception {
        final UUID bulk = batch(COURT_ONE, SUBMITTER_ONE, Duration.ofMinutes(30), 100);
        final List<UUID> hearings = pending(bulk, COURT_ONE, 100, Duration.ofMinutes(20));
        final Set<UUID> rejected = Set.of(hearings.get(55), hearings.get(65), hearings.get(75), hearings.get(85),
                hearings.get(95));
        rejected.forEach(SlotsIT::rejectedRead);
        final List<Instance> three = List.of(start("instance-a", 10, 10), start("instance-b", 10, 10),
                start("instance-c", 10, 10));

        roundTogether(three);
        assertThat(takers.keySet()).as("the 10 oldest due take the 10 slots; the eleventh waits")
                .containsExactlyInAnyOrderElementsOf(hearings.subList(0, 10));
        assertThat(PipelineInvariants.held(jdbc)).isEqualTo(10);
        assertThat(waitingWithoutSlot()).as("every other hearing still PENDING, with no slot").isEqualTo(90);
        PipelineInvariants.checkAtRest(jdbc, 10);

        commands.hold();
        final Future<?> held = roundTogetherAsync(three);
        assertThat(commands.awaitArrivals(10)).as("the 10 slot holders' saves are in flight at once").isTrue();
        assertThat(commands.inFlight()).isEqualTo(10);
        assertThat(PipelineInvariants.held(jdbc)).as("sampled while every command is held").isEqualTo(10);
        PipelineInvariants.check(jdbc, 10);
        commands.releaseAll();
        held.get(WAIT_SECONDS, TimeUnit.SECONDS);
        for (final UUID holder : hearings.subList(0, 10)) {
            assertThat(PipelineRows.read(jdbc, holder)).as("waiting for its outcome, it keeps its slot")
                    .containsEntry("step", "DRAFT_SENT").containsEntry("unclaimed", true)
                    .containsEntry("due", false);
            assertThat(PipelineRows.read(jdbc, holder).get("inflight_slot")).isNotNull();
        }

        roundTogether(three);
        assertThat(takers).as("no slot freed, so no hearing starts").hasSize(10);

        runToTheEnd(three, 4, 10);

        for (final UUID hearing : hearings) {
            final Map<String, Object> row = PipelineRows.read(jdbc, hearing);
            assertThat(row.get("status") + ";" + row.get("failure_code")).as("every hearing runs to a final status")
                    .isEqualTo(rejected.contains(hearing) ? "TECHNICAL_FAILURE;REQUEST_REJECTED" : "SUCCESS;null");
            assertThat(row.get("inflight_slot")).as("its slot released with the final move").isNull();
        }
        assertThat(commands.sent()).as("no command sent twice, none by two instances at once")
                .doesNotHaveDuplicates().hasSize(95 * 3);
        assertThat(commands.overlaps()).as("no hearing run by two instances at once").isZero();
        for (final UUID hearing : hearings) {
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(QUERY + hearing)));
        }
        assertThat(PipelineInvariants.held(jdbc)).isZero();
        PipelineInvariants.checkAtRest(jdbc, 10);
    }

    @Test
    @DisplayName("Every slot held: a held hearing's outcome runs on the next poll, ahead of waiting hearings (scenario 2)")
    void a_slot_holders_next_step_should_run_ahead_of_hearings_waiting_for_a_slot() throws Exception {
        final UUID bulk = batch(COURT_ONE, SUBMITTER_ONE, Duration.ofMinutes(30), 30);
        final List<UUID> hearings = pending(bulk, COURT_ONE, 30, Duration.ofMinutes(20));
        final List<Instance> three = List.of(start("instance-a", 10, 10), start("instance-b", 10, 10),
                start("instance-c", 10, 10));
        final Instance oneWorker = start("instance-one-worker", 10, 1);
        roundTogether(three);
        roundTogether(three);
        assertThat(PipelineInvariants.held(jdbc)).as("every slot held, each waiting for its save").isEqualTo(10);
        assertThat(holders().keySet()).as("by the 10 oldest due").containsExactlyInAnyOrderElementsOf(hearings.subList(0, 10));
        final UUID first = hearings.get(3);
        final UUID second = hearings.get(4);
        final UUID done = hearings.get(5);

        PipelineRows.saved(jdbc, first);
        oneWorker.poller().poll();

        assertThat(commands.lastSent()).as("the holder runs on the next poll though due after every waiting hearing")
                .isEqualTo(attendanceId(bulk, first));
        assertThat(takers).as("no waiting hearing took a slot").hasSize(10);

        PipelineRows.saved(jdbc, second);
        shareSucceeded(bulk, done);
        oneWorker.poller().poll();
        assertThat(commands.lastSent()).as("a slot free, still the holder first")
                .isEqualTo(attendanceId(bulk, second));
        assertThat(takers).hasSize(10);

        oneWorker.poller().poll();
        assertThat(takers.keySet()).as("then the oldest waiting hearing takes the freed slot")
                .containsExactlyInAnyOrderElementsOf(hearings.subList(0, 11));
        PipelineInvariants.checkAtRest(jdbc, 10);
    }

    @Test
    @DisplayName("The cap raised from 10 to 15 and the service restarted: up to 15 run at once (scenario 3)")
    void a_cap_raised_to_15_should_run_15_at_once_after_the_restart() throws Exception {
        final UUID bulk = batch(COURT_ONE, SUBMITTER_ONE, Duration.ofMinutes(30), 30);
        final List<UUID> hearings = pending(bulk, COURT_ONE, 30, Duration.ofMinutes(20));
        roundTogether(List.of(start("instance-a", 10, 10), start("instance-b", 10, 10), start("instance-c", 10, 10)));
        assertThat(PipelineInvariants.held(jdbc)).isEqualTo(10);

        final List<Instance> restarted = List.of(start("instance-a2", 15, 10), start("instance-b2", 15, 10),
                start("instance-c2", 15, 10));
        roundTogether(restarted);

        assertThat(PipelineInvariants.held(jdbc)).as("up to 15 run at once").isEqualTo(15);
        assertThat(takers.keySet()).as("the 15 oldest due").containsExactlyInAnyOrderElementsOf(hearings.subList(0, 15));
        assertThat(takers.values()).extracting(Taker::slot).as("slots 1 to 15")
                .containsExactlyInAnyOrderElementsOf(IntStream.rangeClosed(1, 15).boxed().toList());
        PipelineInvariants.checkAtRest(jdbc, 15);

        new JdbcInflightSlots(jdbc).ensure(5);
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight").query(Integer.class).single())
                .as("a lower cap at start-up deletes no slot").isEqualTo(15);
    }

    @Test
    @DisplayName("The cap lowered to 5: slots 6 to 10 finish and none is taken above 5 (scenario 3)")
    void a_cap_lowered_to_5_should_let_slots_6_to_10_finish_and_take_none_above_5() throws Exception {
        final UUID bulk = batch(COURT_ONE, SUBMITTER_ONE, Duration.ofMinutes(30), 30);
        final List<UUID> hearings = pending(bulk, COURT_ONE, 30, Duration.ofMinutes(20));
        final List<Instance> before = List.of(start("instance-a", 10, 10), start("instance-b", 10, 10),
                start("instance-c", 10, 10));
        roundTogether(before);
        roundTogether(before);
        final Map<UUID, Integer> heldAbove5 = holders().entrySet().stream().filter(held -> held.getValue() > 5)
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        assertThat(heldAbove5).as("slots 6 to 10 held before the restart").hasSize(5);
        final int takenBefore = takers.size();

        final List<Instance> lowered = List.of(start("instance-a2", 5, 10), start("instance-b2", 5, 10),
                start("instance-c2", 5, 10));
        runToTheEnd(lowered, 3, 10, () -> {
            assertThat(holders().entrySet()).as("a slot above 5 is only ever one held since before the restart")
                    .allMatch(held -> held.getValue() <= 5 || Objects.equals(heldAbove5.get(held.getKey()), held.getValue()));
            assertThat(takers.values()).filteredOn(taker -> taker.order() > takenBefore).extracting(Taker::slot)
                    .as("no hearing takes a slot above 5 after the restart").allMatch(slot -> slot <= 5);
        });

        for (final UUID hearing : heldAbove5.keySet()) {
            assertThat(PipelineRows.read(jdbc, hearing)).as("the hearings on slots 6 to 10 finish")
                    .containsEntry("status", "SUCCESS");
        }
        assertThat(hearings).allMatch(hearing -> "SUCCESS".equals(PipelineRows.read(jdbc, hearing).get("status")));
        assertThat(takers.values()).filteredOn(taker -> taker.order() > takenBefore).hasSize(20);
        PipelineInvariants.checkAtRest(jdbc, 10);
    }

    @Test
    @DisplayName("A rolling deploy with instances at 10 and 5: the one at 5 never takes a slot above 5 (scenario 3)")
    void mixed_caps_should_keep_the_instance_at_5_at_or_below_5_and_hold_at_most_10() throws Exception {
        final UUID bulk = batch(COURT_ONE, SUBMITTER_ONE, Duration.ofMinutes(30), 40);
        final List<UUID> hearings = pending(bulk, COURT_ONE, 40, Duration.ofMinutes(20));
        final Instance atFive = start("instance-new", 5, 10);
        final List<Instance> mixed = List.of(atFive, start("instance-old-a", 10, 10), start("instance-old-b", 10, 10));

        atFive.poller().poll();
        assertThat(takers.values()).extracting(Taker::slot).as("alone, the instance at 5 fills slots 1 to 5 only")
                .containsExactlyInAnyOrder(1, 2, 3, 4, 5);
        runToTheEnd(mixed, 3, 10);

        assertThat(takers.values()).filteredOn(taker -> "instance-new".equals(taker.owner())).extracting(Taker::slot)
                .as("the instance at 5 never takes a slot above 5").isNotEmpty().allMatch(slot -> slot <= 5);
        assertThat(takers.values()).filteredOn(taker -> !"instance-new".equals(taker.owner()))
                .extracting(Taker::slot).as("the instances at 10 take up to 10").allMatch(slot -> slot <= 10)
                .anyMatch(slot -> slot > 5);
        assertThat(hearings).allMatch(hearing -> "SUCCESS".equals(PipelineRows.read(jdbc, hearing).get("status")));
        PipelineInvariants.checkAtRest(jdbc, 10);
    }

    @Test
    @DisplayName("Free slots go oldest due first, then the earlier batch, across courts and submitters (scenario 4)")
    void free_slots_should_go_oldest_due_first_then_to_the_earlier_batch() throws Exception {
        // A due first; then B (another court and submitter); C, created before B, has later hearings; at
        // each of D's and E's shared due times, D (created first, the higher bulk id) comes before E.
        final UUID batchA = batch(COURT_ONE, SUBMITTER_ONE, Duration.ofMinutes(50), 12);
        final UUID batchC = batch(COURT_ONE, SUBMITTER_ONE, Duration.ofMinutes(45), 6);
        final UUID batchB = batch(COURT_TWO, SUBMITTER_TWO, Duration.ofMinutes(40), 12);
        final UUID batchD = batch(UUID.fromString("ffffffff-0000-4000-8000-00000000000d"), COURT_TWO, SUBMITTER_ONE,
                Duration.ofMinutes(35), 4);
        final UUID batchE = batch(UUID.fromString("00000000-0000-4000-8000-00000000000e"), COURT_ONE, SUBMITTER_TWO,
                Duration.ofMinutes(30), 4);
        final List<UUID> a = pending(batchA, COURT_ONE, 12, Duration.ofMinutes(30));
        final List<UUID> b = pending(batchB, COURT_TWO, 12, Duration.ofMinutes(25));
        final List<UUID> c = pending(batchC, COURT_ONE, 6, Duration.ofMinutes(10));
        final List<UUID> expected = new ArrayList<>(a);
        expected.addAll(b);
        for (int each = 0; each < 4; each++) {
            final Duration due = Duration.ofMinutes(20).minusSeconds(each);
            expected.add(pendingAt(batchD, COURT_TWO, due));
            expected.add(pendingAt(batchE, COURT_ONE, due));
        }
        expected.addAll(c);
        final List<Instance> inTurn = List.of(start("instance-a", 10, 10), start("instance-b", 10, 10),
                start("instance-c", 10, 10));

        runToTheEnd(inTurn, 2, 10, () -> {}, false);

        assertThat(takers.entrySet().stream().sorted(Comparator.comparingInt(taker -> taker.getValue().order()))
                .map(Map.Entry::getKey).toList()).as("the order hearings took a slot").containsExactlyElementsOf(expected);
        assertThat(expected).allMatch(hearing -> "SUCCESS".equals(PipelineRows.read(jdbc, hearing).get("status")));
        PipelineInvariants.checkAtRest(jdbc, 10);
    }

    // ---- instances and rounds ----

    /**
     * Starts an instance: its start-up makes sure of the slots up to its cap, then its own row store,
     * worker, template pass, poller and executor.
     */
    @SuppressWarnings("PMD.CloseResource") // the workers' executor is shut down after the test, in stopInstances
    private Instance start(final String owner, final int cap, final int workers) {
        new JdbcInflightSlots(jdbc).ensure(cap);
        final RecordingRows rows = new RecordingRows(owner, cap);
        final PipelineWorker worker = new PipelineWorker(rows, commands, new JdbcBatches(jdbc),
                new NotepadDefinitionsClient(Loopback.baseUrl(WIREMOCK), CONNECT, READ, new NoOpCallObserver(),
                        BACKOFF.budget(), Ticker.systemTicker(), 10),
                readStep, new PermissionSweep(rows), new WaitAgainExpiredWaitRule(), new UnreachableUnconfirmedMove(),
                new PipelineWorker.Settings(EVENT_WAIT, SEND_WINDOW, CONNECT.plus(READ), RESERVE, IDLE, BACKOFF),
                new NoOpPipelineObserver(), Clock.systemUTC());
        final ExecutorService runs = Executors.newFixedThreadPool(workers);
        final Instance instance = new Instance(owner, new PipelinePoller(() -> true, () -> true, rows,
                new TemplatePass(rows), worker, runs, workers, new NoOpPipelineObserver()), runs);
        started.add(instance);
        return instance;
    }

    /** One round: every instance polls at once, released together by a latch; returns once all have ended. */
    private void roundTogether(final List<Instance> group) throws Exception {
        roundTogetherAsync(group).get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private Future<?> roundTogetherAsync(final List<Instance> group) {
        final CountDownLatch go = new CountDownLatch(1);
        final List<Future<?>> polls = group.stream().<Future<?>>map(instance -> pollers.submit(() -> {
            go.await();
            instance.poller().poll();
            return null;
        })).toList();
        go.countDown();
        return pollers.submit(() -> {
            for (final Future<?> poll : polls) {
                poll.get(WAIT_SECONDS, TimeUnit.SECONDS);
            }
            return null;
        });
    }

    private void runToTheEnd(final List<Instance> group, final int outcomesPerRound, final int largestCap)
            throws Exception {
        runToTheEnd(group, outcomesPerRound, largestCap, () -> {});
    }

    private void runToTheEnd(final List<Instance> group, final int outcomesPerRound, final int largestCap,
                             final Runnable afterEachRound) throws Exception {
        runToTheEnd(group, outcomesPerRound, largestCap, afterEachRound, true);
    }

    /**
     * Rounds until no row is open: a few outcomes written, then a round of polls (together, or one
     * instance after another). After each round the invariants hold, and no more hearings started than
     * there were free slots.
     */
    private void runToTheEnd(final List<Instance> group, final int outcomesPerRound, final int largestCap,
                             final Runnable afterEachRound, final boolean together) throws Exception {
        int rounds = 0;
        while (open() > 0) {
            rounds += 1;
            assertThat(rounds).as("the batch settles").isLessThanOrEqualTo(MOST_ROUNDS);
            recordOutcomes(outcomesPerRound);
            final int free = largestCap - PipelineInvariants.held(jdbc);
            final int takenBefore = takers.size();
            final int openBefore = open();
            if (together) {
                roundTogether(group);
            } else {
                for (final Instance instance : group) {
                    instance.poller().poll();
                }
            }
            assertThat(takers.size() - takenBefore).as("a hearing starts only on a slot free or freed in the round")
                    .isLessThanOrEqualTo(free + openBefore - open());
            PipelineInvariants.checkAtRest(jdbc, largestCap);
            afterEachRound.run();
        }
    }

    // ---- outcomes, as 005 writes them ----

    /** Writes the outcomes of up to the given number of hearings waiting for one, oldest command first. */
    private void recordOutcomes(final int most) {
        final List<Map<String, Object>> waiting = jdbc.sql("""
                        SELECT bulk_id, hearing_id, step, pending_defendant_id FROM bulk_resulting_hearing
                        WHERE status = 'IN_PROGRESS' AND claim_token IS NULL AND next_attempt_at > now()
                          AND step IN ('DRAFT_SENT', 'ATTENDANCE_SENT', 'SHARE_SENT')
                        ORDER BY step_started_at, hearing_id
                        LIMIT :most""")
                .param("most", most).query().listOfRows();
        for (final Map<String, Object> row : waiting) {
            final UUID hearing = (UUID) row.get("hearing_id");
            switch ((String) row.get("step")) {
                case "DRAFT_SENT" -> PipelineRows.saved(jdbc, hearing);
                case "ATTENDANCE_SENT" -> PipelineRows.confirm(jdbc, hearing, (UUID) row.get("pending_defendant_id"));
                default -> shareSucceeded((UUID) row.get("bulk_id"), hearing);
            }
        }
    }

    /** The share's success as 005 records it (row contract, Final): SUCCESS, the slot freed and the batch rolled up. */
    private void shareSucceeded(final UUID bulk, final UUID hearing) {
        final OutcomeRollup rollup = new OutcomeRollup(jdbc, new NoOpPipelineObserver());
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            final boolean held = rollup.lockBatchAndSlot(bulk, hearing);
            assertThat(jdbc.sql("""
                            UPDATE bulk_resulting_hearing h
                               SET status = 'SUCCESS', failure_code = NULL, failure_detail = NULL,
                                   shared_by = b.created_by, shared_at = now(), next_attempt_at = NULL,
                                   inflight_slot = NULL, claim_owner = NULL, claim_token = NULL,
                                   claim_expires_at = NULL, claim_deadline_at = NULL,
                                   row_version = h.row_version + 1, updated_at = now()
                              FROM bulk_resulting b
                             WHERE b.bulk_id = h.bulk_id AND h.bulk_id = :b AND h.hearing_id = :h""")
                    .param("b", bulk).param("h", hearing).update()).isEqualTo(1);
            rollup.freeSlotAndRollUp(bulk, hearing, held);
        });
    }

    // ---- seeding and reading ----

    private UUID batch(final UUID court, final UUID submitter, final Duration createdAgo, final int hearings) {
        return batch(UUID.randomUUID(), court, submitter, createdAgo, hearings);
    }

    private UUID batch(final UUID bulk, final UUID court, final UUID submitter, final Duration createdAgo,
                       final int hearings) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode, created_at)
                        VALUES (:b, :u, 'hash', :court, CAST(:day AS date), CAST(:day AS date), CAST(:t AS jsonb),
                                'NOT_PRESENT', CAST(:c AS jsonb), 'IN_PROGRESS', :n, 'enforce',
                                CAST(:base AS timestamptz) - :ago * interval '1 millisecond')""")
                .param("base", base).param("b", bulk).param("u", submitter).param("court", court).param("day", PipelineRows.DAY)
                .param("t", PipelineRows.TEMPLATE).param("c", PipelineRows.CLERK).param("n", hearings)
                .param("ago", createdAgo.toMillis())
                .update();
        return bulk;
    }

    /** Seeds PENDING rows as 003 hands them over, each due a second after the one before, the first due {@code dueAgo} ago. */
    private List<UUID> pending(final UUID bulk, final UUID court, final int count, final Duration dueAgo) {
        final List<UUID> hearings = new ArrayList<>();
        for (int each = 0; each < count; each++) {
            hearings.add(pendingAt(bulk, court, dueAgo.minusSeconds(each)));
        }
        return hearings;
    }

    private UUID pendingAt(final UUID bulk, final UUID court, final Duration dueAgo) {
        final UUID hearing = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, next_attempt_at)
                        VALUES (:b, :h, 'PENDING', CAST(:base AS timestamptz) - :ago * interval '1 millisecond')""")
                .param("base", base).param("b", bulk).param("h", hearing).param("ago", dueAgo.toMillis()).update();
        WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + hearing)).willReturn(okJson("""
                {"hearing": {"id": "%s", "courtCentre": {"id": "%s"}, "hasSharedResults": false,
                  "hearingDays": [{"sittingDay": "%sT10:00:00.000Z", "hasSharedResults": false}],
                  "courtApplications": [], "prosecutionCases": [
                    {"id": "%s", "defendants": [{"id": "%s", "offences": [{"id": "%s"}]}]}]}}"""
                .formatted(hearing, court, PipelineRows.DAY, CASE, PipelineRows.D1, OFFENCE))));
        return hearing;
    }

    /** Hearing refuses the read of this hearing (400): the worker's final move, REQUEST_REJECTED. */
    private static void rejectedRead(final UUID hearing) {
        WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + hearing)).atPriority(1).willReturn(aResponse().withStatus(400)));
    }

    /** The attendance's correlation id in attempt 1, for the one defendant. */
    private static String attendanceId(final UUID bulk, final UUID hearing) {
        return bulk + ":" + hearing + ":" + PipelineRows.DAY + ":1:att:" + PipelineRows.D1;
    }

    private int open() {
        return jdbc.sql("SELECT count(*) FROM bulk_resulting_hearing WHERE status IN ('PENDING', 'IN_PROGRESS')")
                .query(Integer.class).single();
    }

    private int waitingWithoutSlot() {
        return jdbc.sql("""
                        SELECT count(*) FROM bulk_resulting_hearing
                        WHERE status = 'PENDING' AND inflight_slot IS NULL AND step IS NULL""")
                .query(Integer.class).single();
    }

    /** The slots held, by hearing. */
    private Map<UUID, Integer> holders() {
        final Map<UUID, Integer> held = new HashMap<>();
        jdbc.sql("SELECT hearing_id, token_id FROM bulk_inflight WHERE hearing_id IS NOT NULL")
                .query((rs, rowNum) -> held.put(rs.getObject("hearing_id", UUID.class), rs.getInt("token_id")))
                .list();
        return held;
    }

    // ---- test doubles ----

    /** One instance of the service: its poller (over its own store, worker and template pass) and its workers. */
    private record Instance(String owner, PipelinePoller poller, ExecutorService runs) {
    }

    /** A hearing's first claim: which instance, at which cap, took which slot, and in what order. */
    private record Taker(String owner, int cap, int slot, int order) {
    }

    /** An instance's row store that notes each hearing's first claim, the one that took its slot. */
    private final class RecordingRows extends JdbcHearingRows {

        private final String owner;
        private final int cap;

        RecordingRows(final String owner, final int cap) {
            super(jdbc, new TransactionTemplate(transactionManager), new JdbcHearingRows.Settings(CLAIM, DEADLINE,
                    BACKOFF.budget(), RESERVE, IDLE, cap), new NoOpPipelineObserver(), new JdbcDraftOwners(jdbc));
            this.owner = owner;
            this.cap = cap;
        }

        @Override
        @SuppressWarnings("PMD.AvoidInstantiatingObjectsInLoops") // one note per hearing claimed
        public List<PipelineRow> claim(final String claimOwner, final int limit, final Set<UUID> admitted) {
            final List<PipelineRow> claimed = super.claim(claimOwner, limit, admitted);
            synchronized (claimLock) {
                for (final PipelineRow row : claimed) {
                    takers.computeIfAbsent(row.ref().hearingId(),
                            hearing -> new Taker(owner, cap, row.inflightSlot(), claimOrder.incrementAndGet()));
                }
            }
            return claimed;
        }
    }

    /**
     * Hearing's commands: each accepted, its correlation id noted; while held, every command waits
     * until released, so runs can be sampled in progress. A command for a hearing that already has one
     * in progress is counted as an overlap.
     */
    private static final class HoldingCommands implements HearingCommands {

        private final List<String> sentIds = Collections.synchronizedList(new ArrayList<>());
        private final Set<UUID> running = ConcurrentHashMap.newKeySet();
        private final AtomicInteger overlapCount = new AtomicInteger();
        private final AtomicInteger inFlightCount = new AtomicInteger();
        private final Semaphore arrived = new Semaphore(0);
        private volatile CountDownLatch gate = new CountDownLatch(0);

        @Override
        public CallResult attendance(final AttendanceCommand command, final SendWindow window) {
            return send(command.hearingId(), command.correlationId());
        }

        @Override
        public CallResult share(final ShareCommand command, final SendWindow window) {
            return send(command.hearingId(), command.correlationId());
        }

        @Override
        public CallResult save(final SaveCommand command, final SendWindow window) {
            return send(command.hearingId(), command.correlationId());
        }

        private CallResult send(final UUID hearing, final String correlationId) {
            if (!running.add(hearing)) {
                overlapCount.incrementAndGet();
            }
            inFlightCount.incrementAndGet();
            try {
                sentIds.add(correlationId);
                arrived.release();
                if (!gate.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("A held command was never released");
                }
                return new CallResult.Accepted();
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("A held command was interrupted", interrupted);
            } finally {
                inFlightCount.decrementAndGet();
                running.remove(hearing);
            }
        }

        void hold() {
            arrived.drainPermits();
            gate = new CountDownLatch(1);
        }

        void releaseAll() {
            gate.countDown();
        }

        boolean awaitArrivals(final int count) throws InterruptedException {
            return arrived.tryAcquire(count, WAIT_SECONDS, TimeUnit.SECONDS);
        }

        int inFlight() {
            return inFlightCount.get();
        }

        List<String> sent() {
            synchronized (sentIds) {
                return List.copyOf(sentIds);
            }
        }

        String lastSent() {
            synchronized (sentIds) {
                return sentIds.getLast();
            }
        }

        int overlaps() {
            return overlapCount.get();
        }
    }
}

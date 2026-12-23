package uk.gov.hmcts.cp.bulkresulting.cp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.github.benmanes.caffeine.cache.Ticker;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultDefinition;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallAttempt;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.template.NotepadDefinition;

/**
 * Reference data's notepad parse for a short code on the hearing date, read for the save as the
 * submitter (004 contracts/consumed-apis.md, Reference data), classified by FR-034's query column and
 * held per batch; and the same call for the submit's template checks (003 consumed read 7), through the
 * Common Platform HTTP client with its retries and the caller's correlation id ({@code SubmitRead}). The
 * answers have reference data's real shape (STE-42 captures), trimmed; values are synthetic.
 */
class NotepadDefinitionsClientTest {

    private static final String PATH = "/referencedata-query-api/query/api/rest/referencedata/definition";
    private static final String TYPE = "application/vnd.referencedata.notepad.parse-result-definition+json";
    private static final String OPERATION = "referencedata.notepad.parse-result-definition";
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000001");
    private static final UUID OTHER_BULK = UUID.fromString("b0000000-0000-4000-8000-000000000002");
    private static final LocalDate ON = LocalDate.of(2026, 12, 1);
    private static final Duration HOLD = Duration.ofMinutes(15);
    private static final int PARALLELISM = 10;
    private static final Duration ANSWER_BY = Duration.ofSeconds(30);
    private static final UUID PARENT = UUID.fromString("20000000-0000-4000-8000-000000000001");
    private static final UUID CHILD = UUID.fromString("20000000-0000-4000-8000-000000000002");
    private static final UUID DATE_PROMPT = UUID.fromString("40000000-0000-4000-8000-000000000001");
    private static final UUID ROOM_PROMPT = UUID.fromString("40000000-0000-4000-8000-000000000002");
    private static final UUID ADDRESS_PROMPT = UUID.fromString("40000000-0000-4000-8000-000000000003");
    /** A notepad answer as reference data gives it, trimmed: fields the draft does not read are ignored. */
    private static final String BODY = """
            {"resultLineId": "50000000-0000-4000-8000-000000000001", "originalText": "bwtd",
             "resultDefinitionId": "%s", "shortCode": "bwtd", "resultLevel": "O",
             "parts": [{"value": "Synthetic warrant", "state": "RESOLVED", "type": "RESULT"}],
             "childResultDefinitions": [{"code": "%s", "shortCode": "nhmc", "label": "Synthetic next hearing",
                                         "ruleType": "mandatory", "excludedFromResults": false}],
             "label": "Synthetic warrant", "resultDefinitionGroup": "Enforcement,bulkResulting",
             "promptChoices": [
               {"code": "%s", "promptOrder": 100, "promptRef": "HDATE", "label": "Date of hearing", "type": "DATE",
                "required": true, "hidden": false, "fixedList": [], "nameAddressList": []},
               {"code": "%s", "promptOrder": 300, "promptRef": "HCROOM", "label": "Courtroom", "type": "INT",
                "componentType": "HCROOM", "minValue": "1", "maxValue": "99"},
               {"code": "%s", "promptOrder": 400, "promptRef": "hCHOUSE", "label": "Courthouse",
                "type": "NAMEADDRESS", "componentLabel": "hCHOUSE",
                "children": [{"label": "Courthouse organisation name", "type": "TXT",
                              "promptRef": "hCHOUSEOrganisationName", "partName": "OrganisationName", "code": "%s"},
                             {"label": "Courthouse post code", "type": "TXT", "promptRef": "hCHOUSEPostCode",
                              "partName": "PostCode", "code": "%s"}],
                "nameAddressList": []}],
             "unscheduled": false}""".formatted(PARENT, CHILD, DATE_PROMPT, ROOM_PROMPT, ADDRESS_PROMPT,
            ADDRESS_PROMPT, ADDRESS_PROMPT);
    private static final ResultDefinition DEFINITION = new ResultDefinition(PARENT, "Enforcement,bulkResulting",
            List.of(new ResultDefinition.PromptChoice(DATE_PROMPT, "HDATE", "Date of hearing", "DATE", null, false, List.of()),
                    new ResultDefinition.PromptChoice(ROOM_PROMPT, "HCROOM", "Courtroom", "INT", "HCROOM", false, List.of()),
                    new ResultDefinition.PromptChoice(ADDRESS_PROMPT, "hCHOUSE", "Courthouse", "NAMEADDRESS", null, false,
                            List.of("hCHOUSEOrganisationName", "hCHOUSEPostCode"))),
            List.of(new ResultDefinition.Child(CHILD, "mandatory")));
    /** Reference data's answer for a short code it cannot resolve on the date: no definition. */
    private static final String UNRESOLVED = """
            {"originalText": "zzzz", "parts": [{"value": "zzzz", "state": "UNRESOLVED", "type": "TXT"}],
             "promptChoices": []}""";
    private static final WireMockServer WIREMOCK = new WireMockServer(Loopback.wireMockOptions());

    private CallObserver observer;
    private MovableTicker ticker;
    private NotepadDefinitionsClient notepad;

    @BeforeAll
    static void start() {
        WIREMOCK.start();
    }

    @AfterAll
    static void stop() {
        WIREMOCK.stop();
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
        observer = mock(CallObserver.class);
        ticker = new MovableTicker();
        notepad = client(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(5));
    }

    private NotepadDefinitionsClient client(final String baseUrl, final Duration readTimeout) {
        return client(baseUrl, readTimeout, PARALLELISM);
    }

    private NotepadDefinitionsClient client(final String baseUrl, final Duration readTimeout, final int parallelism) {
        return new NotepadDefinitionsClient(baseUrl, Duration.ofSeconds(2), readTimeout, observer, HOLD, ticker,
                parallelism);
    }

    private static void answer(final String shortCode, final ResponseDefinitionBuilder answer) {
        WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("originalText", equalTo(shortCode))
                .willReturn(answer));
    }

    private static void answer(final ResponseDefinitionBuilder answer) {
        answer("BWTD", answer);
    }

    private static int reads(final String shortCode) {
        return WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(PATH))
                .withQueryParam("originalText", equalTo(shortCode))).size();
    }

    private QueryResult<Optional<ResultDefinition>> read() {
        return notepad.definition("BWTD", ON, SUBMITTER);
    }

    private CallAttempt attempt() {
        final ArgumentCaptor<CallAttempt> attempt = ArgumentCaptor.forClass(CallAttempt.class);
        verify(observer).attemptEnded(attempt.capture());
        return attempt.getValue();
    }

    /** A Caffeine time source the test moves on by hand. */
    private static final class MovableTicker implements Ticker {

        private final AtomicLong nanos = new AtomicLong(1_000L);

        @Override
        public long read() {
            return nanos.get();
        }

        void advance(final Duration by) {
            nanos.addAndGet(by.toNanos());
        }
    }

    @Nested
    class OneRead {

        @Test
        void the_short_code_should_be_read_as_the_submitter_on_the_date_in_magistrates_with_the_exact_media_type() {
            answer(okJson(BODY));

            read();

            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(PATH))
                    .withQueryParam("originalText", equalTo("BWTD"))
                    .withQueryParam("orderedDate", equalTo("2026-12-01"))
                    .withQueryParam("hearingJurisdiction", equalTo("MAGISTRATES"))
                    .withHeader("Accept", equalTo(TYPE))
                    .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", absent()));
        }

        @Test
        void the_fields_read_should_be_mapped() {
            answer(okJson(BODY));

            assertThat(read()).isEqualTo(new QueryResult.Ok<>(Optional.of(DEFINITION)));
        }

        @Test
        void a_short_code_reference_data_cannot_resolve_should_be_no_definition() {
            answer(okJson(UNRESOLVED));

            assertThat(read()).isEqualTo(new QueryResult.Ok<>(Optional.empty()));
        }

        @Test
        void null_lists_and_fields_should_be_read_as_none() {
            answer(okJson("{\"resultDefinitionId\": \"" + PARENT + "\", \"promptChoices\": null,"
                    + " \"childResultDefinitions\": null, \"resultDefinitionGroup\": null}"));

            assertThat(read()).isEqualTo(new QueryResult.Ok<>(Optional.of(
                    new ResultDefinition(PARENT, null, List.of(), List.of()))));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"originalText\": \"zzzz\"}", "{\"resultDefinitionId\": null}"})
        void a_definition_id_absent_or_null_should_be_no_definition(final String body) {
            answer(okJson(body));

            assertThat(read()).isEqualTo(new QueryResult.Ok<>(Optional.empty()));
        }

        @Test
        void a_canonical_uuid_in_either_case_should_be_read() {
            answer(okJson("{\"resultDefinitionId\": \"" + PARENT.toString().toUpperCase(Locale.ROOT) + "\"}"));

            assertThat(read()).isEqualTo(new QueryResult.Ok<>(Optional.of(new ResultDefinition(PARENT, null, List.of(),
                    List.of()))));
        }

        @Test
        void a_hidden_choice_should_be_read_as_hidden() {
            answer(okJson("{\"resultDefinitionId\": \"" + PARENT + "\", \"promptChoices\": [{\"code\": \""
                    + DATE_PROMPT + "\", \"promptRef\": \"secret\", \"label\": \"Secret\", \"type\": \"TXT\","
                    + " \"hidden\": true}]}"));

            assertThat(read()).isEqualTo(new QueryResult.Ok<>(Optional.of(new ResultDefinition(PARENT, null,
                    List.of(new ResultDefinition.PromptChoice(DATE_PROMPT, "secret", "Secret", "TXT", null, true,
                            List.of())), List.of()))));
        }

        @ParameterizedTest
        @CsvSource({"401, Refused", "403, Refused", "408, Unavailable", "429, Unavailable", "500, Unavailable",
            "503, Unavailable", "400, Rejected", "404, Rejected"})
        void each_status_should_be_classified(final int status, final String kind) {
            answer(aResponse().withStatus(status));

            assertThat(read().getClass().getSimpleName()).isEqualTo(kind);
        }

        @ParameterizedTest
        @ValueSource(strings = {"[]", "\"text\"",
            "{\"resultDefinitionId\": \"not-a-uuid\"}", "{\"resultDefinitionId\": \"\"}",
            "{\"resultDefinitionId\": \"1-1-1-1-1\"}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-00000000000g\"}",
            "{\"resultDefinitionId\": \"{20000000-0000-4000-8000-000000000001}\"}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\","
                + " \"childResultDefinitions\": [{\"code\": \"2-0-0-0-2\", \"ruleType\": \"optional\"}]}",
            "{\"resultDefinitionId\": \" \"}", "{\"resultDefinitionId\": 7}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\", \"promptChoices\": [{\"code\":"
                + " \"30000000-0000-4000-8000-000000000001\", \"type\": \"NAMEADDRESS\", \"children\": [{}]}]}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\","
                + " \"childResultDefinitions\": [{\"code\": \"20000000-0000-4000-8000-000000000002\"}]}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\", \"promptChoices\": {}}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\", \"promptChoices\": [1]}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\", \"promptChoices\": [{}]}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\", \"promptChoices\": [{\"code\":"
                + " \"30000000-0000-4000-8000-000000000001\", \"promptRef\": \"HDATE\"}]}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\", \"promptChoices\": [{\"promptRef\":"
                + " \"HDATE\", \"type\": \"DATE\"}]}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\", \"promptChoices\": [{\"code\":"
                + " \"30000000-0000-4000-8000-000000000001\", \"type\": \"NAMEADDRESS\", \"children\": {}}]}",
            "{\"resultDefinitionId\": \"20000000-0000-4000-8000-000000000001\","
                + " \"childResultDefinitions\": [{\"ruleType\": \"optional\"}]}"})
        void an_answer_lacking_what_the_save_needs_should_be_unreadable(final String body) {
            answer(okJson(body));

            assertThat(read()).isEqualTo(new QueryResult.Unreadable<>());
        }

        @Test
        void a_reset_should_be_unavailable() {
            answer(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER));

            assertThat(read()).isEqualTo(new QueryResult.Unavailable<>("failure=reset"));
        }

        @Test
        void a_read_timeout_should_be_unavailable_and_told_to_the_call_hook_as_the_reference_data_read() {
            answer(okJson(BODY).withFixedDelay(1500));

            assertThat(client(Loopback.baseUrl(WIREMOCK), Duration.ofMillis(200)).definition("BWTD", ON, SUBMITTER))
                    .isEqualTo(new QueryResult.Unavailable<>("failure=timeout"));
            assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                    "referencedata", OPERATION, "pipeline", "save", CallAttempt.Outcome.NO_ANSWER, null, "timeout",
                    Duration.ZERO, 1, true));
        }

        @Test
        void a_refused_connection_should_be_unavailable() throws IOException {
            final int closedPort;
            try (ServerSocket socket = new ServerSocket(0)) {
                closedPort = socket.getLocalPort();
            }

            assertThat(client(Loopback.baseUrl(closedPort), Duration.ofSeconds(5)).definition("BWTD", ON, SUBMITTER))
                    .isEqualTo(new QueryResult.Unavailable<>("failure=connection-refused"));
        }

        @Test
        void a_used_answer_should_be_told_to_the_call_hook_as_the_save_steps_reference_data_read() {
            answer(okJson(BODY));

            read();

            assertThat(attempt()).usingRecursiveComparison().ignoringFields("elapsed").isEqualTo(new CallAttempt(
                    "referencedata", OPERATION, "pipeline", "save", CallAttempt.Outcome.SUCCESS, 200, null,
                    Duration.ZERO, 1, true));
        }

        @Test
        void the_single_read_should_never_be_held() {
            answer(okJson(BODY));

            read();
            read();

            assertThat(reads("BWTD")).isEqualTo(2);
        }
    }

    @Nested
    class HeldPerBatch {

        private QueryResult<Map<String, ResultDefinition>> definitions(final UUID bulkId,
                                                                       final List<String> shortCodes) {
            return notepad.definitions(bulkId, shortCodes, ON, SUBMITTER, System.nanoTime() + ANSWER_BY.toNanos());
        }

        @Test
        void each_distinct_short_code_should_be_read_once_and_answered_by_short_code() {
            answer(okJson(BODY));
            answer("ZZZZ", okJson(UNRESOLVED));

            final QueryResult<Map<String, ResultDefinition>> result = definitions(BULK,
                    List.of("BWTD", "ZZZZ", "BWTD"));

            assertThat(result).as("a short code with no definition is absent")
                    .isEqualTo(new QueryResult.Ok<>(Map.of("BWTD", DEFINITION)));
            assertThat(List.of(reads("BWTD"), reads("ZZZZ"))).containsExactly(1, 1);
        }

        @Test
        void a_usable_answer_should_be_held_for_the_batch_until_the_hold_ends() {
            answer(okJson(BODY));
            answer("ZZZZ", okJson(UNRESOLVED));

            definitions(BULK, List.of("BWTD", "ZZZZ"));
            ticker.advance(HOLD.minusSeconds(1));
            definitions(BULK, List.of("BWTD", "ZZZZ"));

            assertThat(List.of(reads("BWTD"), reads("ZZZZ"))).as("held, the answer with no definition too")
                    .containsExactly(1, 1);

            ticker.advance(Duration.ofSeconds(2));
            definitions(BULK, List.of("BWTD"));

            assertThat(reads("BWTD")).as("read again once the hold has ended").isEqualTo(2);
        }

        @Test
        void another_batch_should_read_for_itself() {
            answer(okJson(BODY));

            definitions(BULK, List.of("BWTD"));
            definitions(OTHER_BULK, List.of("BWTD"));

            assertThat(reads("BWTD")).isEqualTo(2);
        }

        @Test
        void the_first_failed_read_in_template_order_should_be_the_result_and_never_held() {
            answer(okJson(BODY));
            answer("ZZZZ", aResponse().withStatus(503));
            answer("LATER", aResponse().withStatus(403));

            assertThat(definitions(BULK, List.of("BWTD", "ZZZZ", "LATER")))
                    .isEqualTo(new QueryResult.Unavailable<>("status=503"));

            answer("ZZZZ", okJson(UNRESOLVED));

            assertThat(definitions(BULK, List.of("BWTD", "ZZZZ")))
                    .isEqualTo(new QueryResult.Ok<>(Map.of("BWTD", DEFINITION)));
            assertThat(List.of(reads("BWTD"), reads("ZZZZ"))).as("the usable answer held, the failed one read again")
                    .containsExactly(1, 2);
        }

        @ParameterizedTest
        @CsvSource({"403, Refused", "400, Rejected"})
        void a_refused_or_rejected_read_should_be_the_result(final int status, final String kind) {
            answer(aResponse().withStatus(status));

            assertThat(definitions(BULK, List.of("BWTD")).getClass().getSimpleName()).isEqualTo(kind);
        }

        @Test
        void an_unreadable_read_should_be_the_result() {
            answer(okJson("[]"));

            assertThat(definitions(BULK, List.of("BWTD"))).isEqualTo(new QueryResult.Unreadable<>());
        }

        @Test
        void a_malformed_answer_should_be_unreadable_and_not_held() {
            answer(okJson("{\"resultDefinitionId\": \"" + PARENT + "\", \"promptChoices\": [{\"code\": \""
                    + ADDRESS_PROMPT + "\", \"type\": \"NAMEADDRESS\", \"children\": [{}]}]}"));

            assertThat(definitions(BULK, List.of("BWTD"))).isEqualTo(new QueryResult.Unreadable<>());
            answer(okJson(BODY));

            assertThat(definitions(BULK, List.of("BWTD"))).isEqualTo(new QueryResult.Ok<>(Map.of("BWTD", DEFINITION)));
            assertThat(definitions(BULK, List.of("BWTD"))).isEqualTo(new QueryResult.Ok<>(Map.of("BWTD", DEFINITION)));
            assertThat(reads("BWTD")).as("the malformed answer not held, the good one held").isEqualTo(2);
        }

        @Test
        void a_parallelism_below_1_should_be_refused() {
            assertThatThrownBy(() -> client(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(5), 0))
                    .isInstanceOf(IllegalArgumentException.class);
        }

    }

    /**
     * Reads whose timing the test decides: each short code's read runs the script given for it, so overlap,
     * order and failures are set by latches, never by sleeps or wall-clock bounds.
     */
    @Nested
    class Concurrency {

        private static final long WAIT_SECONDS = 10;
        private static final Script NONE = () -> new QueryResult.Ok<>(Optional.empty());

        private final Map<String, Script> scripts = new ConcurrentHashMap<>();
        private final AtomicInteger inFlight = new AtomicInteger();
        private final AtomicInteger peak = new AtomicInteger();
        private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
        private final List<Thread> readThreads = new CopyOnWriteArrayList<>();
        private final List<String> waitedFor = new CopyOnWriteArrayList<>();
        private final List<CountDownLatch> latches = new CopyOnWriteArrayList<>();
        private final AtomicInteger joiners = new AtomicInteger();

        /** A latch released after each test whatever happens, so no read is left parked. */
        private CountDownLatch latch(final int count) {
            final CountDownLatch latch = new CountDownLatch(count);
            latches.add(latch);
            return latch;
        }

        /** Releases every latch, so no read or caller is left parked; also run after each test. */
        @AfterEach
        void releaseEveryLatch() {
            latches.forEach(latch -> {
                while (latch.getCount() > 0) {
                    latch.countDown();
                }
            });
        }

        /**
         * Polls, at most {@link #WAIT_SECONDS}, until the condition holds; an interrupt ends the wait at once.
         * Only how soon the state is seen depends on the polling, never whether the test passes.
         */
        private static void until(final BooleanSupplier condition) throws InterruptedException {
            final long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
            while (!condition.getAsBoolean()) {
                assertThat(System.nanoTime() - giveUp).as("reached in time").isNegative();
                Thread.sleep(1);
            }
        }

        /** Whether the read thread is parked: waiting for a latch or for the instance's permit. */
        private static boolean parked(final Thread thread) {
            return thread.getState() == Thread.State.WAITING;
        }

        /** What one short code's read does. */
        @FunctionalInterface
        private interface Script {
            QueryResult<Optional<ResultDefinition>> run() throws InterruptedException;
        }

        private Scripted scripted(final int parallelism) {
            return new Scripted(parallelism);
        }

        /** The client with its HTTP read replaced by the scripts. */
        private final class Scripted extends NotepadDefinitionsClient {

            private final AtomicInteger startFailures = new AtomicInteger();

            Scripted(final int parallelism) {
                super(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(2), Duration.ofSeconds(5), observer, HOLD, ticker,
                        parallelism);
            }

            @Override
            public QueryResult<Optional<ResultDefinition>> definition(final String shortCode,
                                                                      final LocalDate orderedDate,
                                                                      final UUID submitterId) {
                calls.computeIfAbsent(shortCode, code -> new AtomicInteger()).incrementAndGet();
                peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                try {
                    return scripts.getOrDefault(shortCode, NONE).run();
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                } finally {
                    inFlight.decrementAndGet();
                }
            }

            @Override
            protected void start(final Runnable read) {
                if (startFailures.getAndDecrement() > 0) {
                    throw new OutOfMemoryError("synthetic: no thread");
                }
                final Thread thread = Thread.ofVirtual().unstarted(read);
                thread.start();
                // Listed once started: interrupting a thread not yet started would do nothing.
                readThreads.add(thread);
            }

            @Override
            protected void joined() {
                joiners.incrementAndGet();
            }

            @Override
            protected void waiting(final String shortCode) {
                waitedFor.add(shortCode);
            }

            void failStarts(final int count) {
                startFailures.set(count);
            }
        }

        private static Script awaiting(final CountDownLatch started, final CountDownLatch release) {
            return () -> {
                started.countDown();
                release.await();
                return new QueryResult.Ok<>(Optional.empty());
            };
        }

        private static long answerBy() {
            return System.nanoTime() + ANSWER_BY.toNanos();
        }

        private int called(final String shortCode) {
            return calls.getOrDefault(shortCode, new AtomicInteger()).get();
        }

        private static void await(final CountDownLatch latch) throws InterruptedException {
            assertThat(latch.await(WAIT_SECONDS, TimeUnit.SECONDS)).as("reached in time").isTrue();
        }

        @Test
        void callers_asking_at_once_should_share_one_read() throws Exception {
            final CountDownLatch started = latch(1);
            final CountDownLatch release = latch(1);
            scripts.put("BWTD", awaiting(started, release));
            final Scripted client = scripted(PARALLELISM);

            try (ExecutorService pool = Executors.newFixedThreadPool(3)) {
                final List<Future<QueryResult<Map<String, ResultDefinition>>>> asked = List.of(
                        pool.submit(() -> client.definitions(BULK, List.of("BWTD"), ON, SUBMITTER, answerBy())),
                        pool.submit(() -> client.definitions(BULK, List.of("BWTD"), ON, SUBMITTER, answerBy())),
                        pool.submit(() -> client.definitions(BULK, List.of("BWTD"), ON, SUBMITTER, answerBy())));
                try {
                    await(started);
                    // The read is still under way, so the other two callers can only have joined it.
                    until(() -> joiners.get() == 2);
                    release.countDown();

                    assertThat(asked).allSatisfy(each -> assertThat(each.get(WAIT_SECONDS, TimeUnit.SECONDS))
                            .isEqualTo(new QueryResult.Ok<>(Map.of())));
                } finally {
                    releaseEveryLatch();
                }
            }
            assertThat(called("BWTD")).isEqualTo(1);
        }

        @ParameterizedTest
        @CsvSource({"10, 4", "2, 2"})
        void the_reads_under_way_should_be_limited_across_the_instance(final int parallelism, final int expected)
                throws Exception {
            final CountDownLatch started = latch(expected);
            final CountDownLatch release = latch(1);
            List.of("AAAA", "BBBB", "CCCC", "DDDD").forEach(code -> scripts.put(code, awaiting(started, release)));
            final Scripted client = scripted(parallelism);

            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                final List<Future<QueryResult<Map<String, ResultDefinition>>>> asked = List.of(
                        pool.submit(() -> client.definitions(BULK, List.of("AAAA", "BBBB"), ON, SUBMITTER, answerBy())),
                        pool.submit(() -> client.definitions(OTHER_BULK, List.of("CCCC", "DDDD"), ON, SUBMITTER,
                                answerBy())));
                try {
                    await(started);
                    // All four reads, of both calls, are started and parked: reading, or queued for a permit.
                    until(() -> readThreads.size() == 4 && readThreads.stream().allMatch(Concurrency::parked));
                    assertThat(inFlight.get()).as("under way at once, both calls together").isEqualTo(expected);
                    assertThat(peak.get()).as("never more").isEqualTo(expected);
                    release.countDown();

                    assertThat(asked).allSatisfy(each -> assertThat(each.get(WAIT_SECONDS, TimeUnit.SECONDS))
                            .isEqualTo(new QueryResult.Ok<>(Map.of())));
                } finally {
                    releaseEveryLatch();
                }
            }
            assertThat(peak.get()).isEqualTo(expected);
        }

        @Test
        void template_order_should_decide_whatever_order_the_reads_end_in() {
            final CountDownLatch laterDone = latch(1);
            scripts.put("LATER", () -> {
                laterDone.countDown();
                return new QueryResult.Refused<>(403);
            });
            scripts.put("ZZZZ", () -> {
                laterDone.await();
                return new QueryResult.Unavailable<>("status=503");
            });

            assertThat(scripted(PARALLELISM).definitions(BULK, List.of("BWTD", "ZZZZ", "LATER"), ON, SUBMITTER,
                    answerBy())).isEqualTo(new QueryResult.Unavailable<>("status=503"));
        }

        @Test
        void the_reads_a_call_started_should_be_waited_for_after_its_first_failure() throws Exception {
            final CountDownLatch failed = latch(1);
            final CountDownLatch laterStarted = latch(1);
            final CountDownLatch releaseLater = latch(1);
            scripts.put("ZZZZ", () -> {
                failed.countDown();
                return new QueryResult.Unavailable<>("status=503");
            });
            scripts.put("LATER", () -> {
                laterStarted.countDown();
                releaseLater.await();
                return new QueryResult.Ok<>(Optional.empty());
            });
            final Scripted client = scripted(PARALLELISM);

            final AtomicReference<Thread> caller = new AtomicReference<>();

            try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
                final Future<QueryResult<Map<String, ResultDefinition>>> asked = pool.submit(() -> {
                    caller.set(Thread.currentThread());
                    return client.definitions(BULK, List.of("ZZZZ", "LATER"), ON, SUBMITTER, answerBy());
                });
                try {
                    await(failed);
                    await(laterStarted);
                    // ZZZZ has failed and LATER is held back. The call must reach its wait for LATER and park
                    // there; one that returns first has skipped the wait.
                    until(() -> asked.isDone() || (waitedFor.contains("LATER")
                            && caller.get().getState() == Thread.State.TIMED_WAITING));
                    assertThat(asked.isDone()).as("the call waits for the read it started").isFalse();
                    assertThat(waitedFor).as("after ZZZZ's failure").containsExactly("ZZZZ", "LATER");
                    releaseLater.countDown();

                    assertThat(asked.get(WAIT_SECONDS, TimeUnit.SECONDS))
                            .isEqualTo(new QueryResult.Unavailable<>("status=503"));
                } finally {
                    releaseEveryLatch();
                }
            }
            assertThat(client.definitions(BULK, List.of("LATER"), ON, SUBMITTER, answerBy()))
                    .isEqualTo(new QueryResult.Ok<>(Map.of()));
            assertThat(called("LATER")).as("and its usable answer held").isEqualTo(1);
        }

        @Test
        void an_answer_not_in_by_the_answer_by_time_should_be_unavailable_and_held_for_the_next_run()
                throws Exception {
            final CountDownLatch started = latch(1);
            final CountDownLatch release = latch(1);
            scripts.put("BWTD", awaiting(started, release));
            final Scripted client = scripted(PARALLELISM);

            assertThat(client.definitions(BULK, List.of("BWTD"), ON, SUBMITTER, System.nanoTime()))
                    .isEqualTo(new QueryResult.Unavailable<>("failure=deadline"));
            await(started);
            release.countDown();

            assertThat(client.definitions(BULK, List.of("BWTD"), ON, SUBMITTER, answerBy()))
                    .isEqualTo(new QueryResult.Ok<>(Map.of()));
            assertThat(called("BWTD")).as("the read went on and its answer was held").isEqualTo(1);
        }

        @Test
        void an_interrupted_wait_should_be_unavailable_and_keep_the_flag() throws Exception {
            final CountDownLatch started = latch(1);
            final CountDownLatch release = latch(1);
            scripts.put("BWTD", awaiting(started, release));
            final Scripted client = scripted(PARALLELISM);
            final QueryResult<Map<String, ResultDefinition>> result;
            final boolean flagKept;

            Thread.currentThread().interrupt();
            try {
                result = client.definitions(BULK, List.of("BWTD"), ON, SUBMITTER, answerBy());
            } finally {
                flagKept = Thread.interrupted();
            }
            await(started);
            release.countDown();

            assertThat(result).isEqualTo(new QueryResult.Unavailable<>("failure=interrupted"));
            assertThat(flagKept).isTrue();
        }

        @Test
        void an_interrupted_read_should_be_unavailable_and_not_held() throws Exception {
            final CountDownLatch started = latch(1);
            final CountDownLatch release = latch(1);
            scripts.put("AAAA", awaiting(started, release));
            final Scripted client = scripted(1);

            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                final Future<QueryResult<Map<String, ResultDefinition>>> first = pool.submit(() -> client.definitions(
                        BULK, List.of("AAAA"), ON, SUBMITTER, answerBy()));
                try {
                    await(started);
                    // AAAA's read thread is listed before BBBB's call starts, so the second thread listed is BBBB's.
                    until(() -> readThreads.size() == 1);
                    final Thread aaaa = readThreads.getFirst();
                    // AAAA holds the only permit; BBBB's read, started after, can only wait for it.
                    final Future<QueryResult<Map<String, ResultDefinition>>> second = pool.submit(() ->
                            client.definitions(BULK, List.of("BBBB"), ON, SUBMITTER, answerBy()));
                    until(() -> readThreads.size() == 2 && parked(readThreads.get(1)));
                    final Thread bbbb = readThreads.get(1);
                    assertThat(bbbb).isNotSameAs(aaaa);
                    bbbb.interrupt();

                    assertThat(second.get(WAIT_SECONDS, TimeUnit.SECONDS))
                            .isEqualTo(new QueryResult.Unavailable<>("failure=interrupted"));
                    release.countDown();
                    assertThat(first.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(new QueryResult.Ok<>(Map.of()));
                } finally {
                    releaseEveryLatch();
                }
            }
            assertThat(called("BBBB")).as("never read").isZero();
            assertThat(client.definitions(BULK, List.of("BBBB"), ON, SUBMITTER, answerBy()))
                    .isEqualTo(new QueryResult.Ok<>(Map.of()));
            assertThat(called("BBBB")).as("not held, so read again").isEqualTo(1);
        }

        @Test
        void an_unexpected_exception_should_be_unreadable_for_every_caller_and_not_held() throws Exception {
            final CountDownLatch started = latch(1);
            final CountDownLatch release = latch(1);
            final AtomicInteger runs = new AtomicInteger();
            scripts.put("BWTD", () -> {
                if (runs.getAndIncrement() == 0) {
                    started.countDown();
                    release.await();
                    throw new IllegalStateException("synthetic");
                }
                return new QueryResult.Ok<>(Optional.empty());
            });
            final Scripted client = scripted(PARALLELISM);

            assertTimeoutPreemptively(Duration.ofSeconds(WAIT_SECONDS), () -> {
                try (ExecutorService pool = Executors.newFixedThreadPool(3)) {
                    final List<Future<QueryResult<Map<String, ResultDefinition>>>> asked = List.of(
                            pool.submit(() -> client.definitions(BULK, List.of("BWTD"), ON, SUBMITTER, answerBy())),
                            pool.submit(() -> client.definitions(BULK, List.of("BWTD"), ON, SUBMITTER, answerBy())));
                    try {
                        await(started);
                        // The second caller shares the failing read, not a fresh one.
                        until(() -> joiners.get() == 1);
                        release.countDown();

                        assertThat(asked).allSatisfy(each -> assertThat(each.get())
                                .isEqualTo(new QueryResult.Unreadable<>()));
                    } finally {
                        releaseEveryLatch();
                    }
                }
            });
            assertThat(client.definitions(BULK, List.of("BWTD"), ON, SUBMITTER, answerBy()))
                    .isEqualTo(new QueryResult.Ok<>(Map.of()));
            assertThat(called("BWTD")).as("read again, not held").isEqualTo(2);
        }

        @Test
        void a_read_that_cannot_start_should_not_be_held_nor_leave_a_caller_waiting() {
            final Scripted client = scripted(PARALLELISM);
            client.failStarts(1);

            assertTimeoutPreemptively(Duration.ofSeconds(WAIT_SECONDS), () -> {
                assertThatThrownBy(() -> client.definitions(BULK, List.of("BWTD"), ON, SUBMITTER, answerBy()))
                        .isInstanceOf(OutOfMemoryError.class);

                assertThat(client.definitions(BULK, List.of("BWTD"), ON, SUBMITTER, answerBy()))
                        .isEqualTo(new QueryResult.Ok<>(Map.of()));
            });
            assertThat(called("BWTD")).isEqualTo(1);
        }
    }

    @Nested
    class SubmitRead {

        private static final int ATTEMPTS = 3;
        private static final String CORRELATION = "correlation-1";
        private static final CallerContext CALLER = new CallerContext(SUBMITTER.toString(), Optional.of(CORRELATION));
        private static final UUID AUTO = UUID.fromString("20000000-0000-4000-8000-000000000009");
        private static final String DURATION_PROMPT = "40000000-0000-4000-8000-000000000004";
        private static final String LIST_PROMPT = "40000000-0000-4000-8000-000000000005";
        /** A notepad answer carrying every field the submit's checks read; values are synthetic. */
        private static final String FULL = """
                {"resultDefinitionId": "%s", "shortCode": "bwtd", "nonStandaloneAncillaryResult": true,
                 "autoPopulateBooleanResult": "%s", "conditionalMandatory": true, "excludedFromResults": false,
                 "promptChoices": [
                   {"code": "%s", "promptRef": "HDATE", "label": "Date of hearing", "type": "DATE", "required": true,
                    "hidden": false, "futureDate": true, "fixedList": [], "nameAddressList": []},
                   {"code": "%s", "promptRef": "HCROOM", "label": "Courtroom", "type": "INT", "minValue": "1",
                    "maxValue": 99, "minLength": "", "maxLength": "3"},
                   {"code": "%s", "promptRef": "PERIOD", "label": "Period", "type": "DURATION", "multipleAllowed": true,
                    "durationSequence": 2,
                    "children": [{"label": "Months", "minValue": "1", "maxValue": "12"},
                                 {"label": "Weeks", "minValue": 0, "maxValue": 52}, {"label": "Days"}]},
                   {"code": "%s", "promptRef": "REASON", "label": "Reason", "type": "FIXLM", "hidden": true,
                    "fixedList": ["First synthetic reason", "Second synthetic reason"]},
                   {"code": "%s", "promptRef": "hCHOUSE", "label": "Courthouse", "type": "NAMEADDRESS",
                    "children": [{"label": "Courthouse organisation name", "type": "TXT", "minLength": "",
                                  "maxLength": "", "promptRef": "hCHOUSEOrganisationName",
                                  "partName": "OrganisationName", "code": "%s", "required": true}]}],
                 "childResultDefinitions": [
                   {"code": "%s", "shortCode": "nhmc", "ruleType": "mandatory", "childResultCodes": ["%s"],
                    "excludedFromResults": true},
                   {"code": "%s", "ruleType": "atleastOneOf"}]}""".formatted(PARENT, AUTO, DATE_PROMPT, ROOM_PROMPT,
                DURATION_PROMPT, LIST_PROMPT, ADDRESS_PROMPT, ADDRESS_PROMPT, CHILD, AUTO, AUTO);

        private NotepadDefinitionsClient submitClient;

        @BeforeEach
        void createSubmitClient() {
            submitClient = new NotepadDefinitionsClient(new CpHttpClient(Loopback.baseUrl(WIREMOCK), Duration.ofSeconds(1),
                    Duration.ofSeconds(2), ATTEMPTS, Duration.ofMillis(1), Duration.ofMillis(1), wait -> {
                    }));
        }

        private NotepadDefinition submitRead() {
            return submitClient.definition("BWTD", ON, CALLER);
        }

        private void assertFailure(final CpDependencyException.Kind kind) {
            assertThatThrownBy(this::submitRead).isInstanceOfSatisfying(CpDependencyException.class, failure -> {
                assertThat(failure.getKind()).isEqualTo(kind);
                assertThat(failure.getDependency()).isEqualTo("referencedata");
            });
        }

        @Test
        void the_short_code_should_be_read_as_the_submitter_with_the_correlation_id_and_the_exact_media_type() {
            answer(okJson(FULL));

            submitRead();

            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(PATH))
                    .withQueryParam("originalText", equalTo("BWTD"))
                    .withQueryParam("orderedDate", equalTo("2026-12-01"))
                    .withQueryParam("hearingJurisdiction", equalTo("MAGISTRATES"))
                    .withHeader("Accept", equalTo(TYPE))
                    .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(CORRELATION)));
        }

        @Test
        void a_caller_without_a_correlation_id_should_send_none() {
            answer(okJson(FULL));

            submitClient.definition("BWTD", ON, new CallerContext(SUBMITTER.toString(), Optional.empty()));

            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(PATH)).withHeader("CPPCLIENTCORRELATIONID", absent()));
        }

        @Test
        void every_field_the_checks_read_should_be_mapped() {
            answer(okJson(FULL));

            assertThat(submitRead()).isEqualTo(new NotepadDefinition(PARENT, true, AUTO, true, false, List.of(
                    new NotepadDefinition.PromptChoice(DATE_PROMPT.toString(), "HDATE", "Date of hearing", "DATE", false,
                            true, false, List.of(), null, null, null, null, true, null, List.of()),
                    new NotepadDefinition.PromptChoice(ROOM_PROMPT.toString(), "HCROOM", "Courtroom", "INT", false, false,
                            false, List.of(), "", "3", "1", "99", false, null, List.of()),
                    new NotepadDefinition.PromptChoice(DURATION_PROMPT, "PERIOD", "Period", "DURATION", false, false, true,
                            List.of(), null, null, null, null, false, 2, List.of(
                                    new NotepadDefinition.PromptPart(null, null, "Months", null, null, false, null, null,
                                            "1", "12"),
                                    new NotepadDefinition.PromptPart(null, null, "Weeks", null, null, false, null, null,
                                            "0", "52"),
                                    new NotepadDefinition.PromptPart(null, null, "Days", null, null, false, null, null,
                                            null, null))),
                    new NotepadDefinition.PromptChoice(LIST_PROMPT, "REASON", "Reason", "FIXLM", true, false, false,
                            List.of("First synthetic reason", "Second synthetic reason"), null, null, null, null, false,
                            null, List.of()),
                    new NotepadDefinition.PromptChoice(ADDRESS_PROMPT.toString(), "hCHOUSE", "Courthouse", "NAMEADDRESS",
                            false, false, false, List.of(), null, null, null, null, false, null, List.of(
                                    new NotepadDefinition.PromptPart(ADDRESS_PROMPT.toString(), "hCHOUSEOrganisationName",
                                            "Courthouse organisation name", "TXT", "OrganisationName", true, "", "",
                                            null, null)))),
                    List.of(new NotepadDefinition.ChildDefinition(CHILD.toString(), "nhmc",
                                    NotepadDefinition.RuleType.MANDATORY, true),
                            new NotepadDefinition.ChildDefinition(AUTO.toString(), null,
                                    NotepadDefinition.RuleType.ATLEAST_ONE_OF, false))));
        }

        @ParameterizedTest
        @CsvSource({"INT, HCROOM, HCROOM", "TXT, ONEOF, ONEOF", "INT, , INT", "INT, '', INT"})
        void a_prompt_choice_should_take_its_component_type_as_its_type_as_the_hearing_user_interface_does(
                final String type, final String componentType, final String read) {
            final String component = componentType == null ? "" : ", \"componentType\": \"" + componentType + "\"";
            answer(okJson("{\"resultDefinitionId\": \"" + PARENT + "\", \"promptChoices\": [{\"code\": \""
                    + ROOM_PROMPT + "\", \"promptRef\": \"HCROOM\", \"type\": \"" + type + "\"" + component + "}]}"));

            assertThat(submitRead().promptChoices()).extracting(NotepadDefinition.PromptChoice::type).containsExactly(read);
        }

        /**
         * The hearing user interface's patch of a one-of (cpp-ui-hearing, results core patch): when its
         * first two children share a promptRef, every child is renamed with its 1-based index, and the
         * line carries those names. A hidden choice is typed HIDDEN first, so it is never renamed.
         */
        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {
            "ONEOF |      | false | refA,refA      | refA1,refA2",
            "ONEOF |      | false | refA,refA,refB | refA1,refA2,refB3",
            "ONEOF |      | false | refA,refB      | refA,refB",
            "ONEOF |      | false | refA           | refA",
            "TXT   | ONEOF| false | refA,refA      | refA1,refA2",
            "ONEOF |      | true  | refA,refA      | refA,refA",
            "NAMEADDRESS | | false | refA,refA     | refA,refA"})
        void a_one_ofs_children_sharing_a_prompt_ref_should_be_renamed_by_index_as_the_hearing_user_interface_does(
                final String type, final String componentType, final boolean hidden, final String refs,
                final String read) {
            final String component = componentType == null ? "" : ", \"componentType\": \"" + componentType + "\"";
            final String[] each = refs.split(",");
            final String children = IntStream.range(0, each.length)
                    .mapToObj(index -> "{\"code\": \"4000000" + index + "-0000-4000-8000-000000000009\", \"promptRef\": \""
                            + each[index] + "\", \"label\": \"Choice " + index + "\", \"type\": \"TXT\"}")
                    .collect(Collectors.joining(", "));
            answer(okJson("{\"resultDefinitionId\": \"" + PARENT + "\", \"promptChoices\": [{\"code\": \""
                    + ROOM_PROMPT + "\", \"promptRef\": \"reason\", \"type\": \"" + type + "\"" + component
                    + ", \"hidden\": " + hidden + ", \"children\": [" + children + "]}]}"));

            assertThat(submitRead().promptChoices().getFirst().children())
                    .extracting(NotepadDefinition.PromptPart::promptRef).containsExactly(read.split(","));
        }

        @Test
        void a_reference_data_shaped_answer_whose_prompt_choices_carry_no_rule_type_should_be_accepted() {
            answer(okJson(BODY));

            final NotepadDefinition definition = submitRead();

            assertThat(definition.resultDefinitionId()).isEqualTo(PARENT);
            assertThat(definition.promptChoices()).extracting(NotepadDefinition.PromptChoice::promptRef)
                    .containsExactly("HDATE", "HCROOM", "hCHOUSE");
            assertThat(definition.childResultDefinitions()).extracting(NotepadDefinition.ChildDefinition::ruleType)
                    .containsExactly(NotepadDefinition.RuleType.MANDATORY);
        }

        @ParameterizedTest
        @ValueSource(strings = {"\"optional\"", "\"oneOf\""})
        void each_rule_type_should_be_read(final String ruleType) {
            answer(okJson("{\"resultDefinitionId\": \"" + PARENT + "\", \"childResultDefinitions\": [{\"code\": \""
                    + CHILD + "\", \"ruleType\": " + ruleType + "}]}"));

            assertThat(submitRead().childResultDefinitions()).extracting(child -> child.ruleType().value())
                    .containsExactly(ruleType.replace("\"", ""));
        }

        @ParameterizedTest
        @ValueSource(strings = {"", ", \"ruleType\": null", ", \"ruleType\": \"\"", ", \"ruleType\": \"required\"",
            ", \"ruleType\": \"Mandatory\"", ", \"ruleType\": 1"})
        void a_child_definition_without_a_valid_rule_type_should_fail(final String ruleType) {
            answer(okJson("{\"resultDefinitionId\": \"" + PARENT + "\", \"childResultDefinitions\": [{\"code\": \""
                    + CHILD + "\"" + ruleType + "}]}"));

            assertFailure(CpDependencyException.Kind.BAD_RESPONSE);
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"originalText\": \"zzzz\", \"promptChoices\": []}", "{\"resultDefinitionId\": null}",
            "{}"})
        void an_answer_with_no_result_definition_id_should_be_a_definition_that_names_none(final String body) {
            answer(okJson(body));

            assertThat(submitRead()).isEqualTo(NotepadDefinition.none());
        }

        @Test
        void the_unresolved_answer_reference_data_gives_should_be_a_definition_that_names_none() {
            answer(okJson(UNRESOLVED));

            assertThat(submitRead().resultDefinitionId()).isNull();
        }

        @ParameterizedTest
        @ValueSource(strings = {"[]", "\"text\"", "{\"resultDefinitionId\": \"not-a-uuid\"}",
            "{\"resultDefinitionId\": 7}", "{\"nonStandaloneAncillaryResult\": \"true\"}",
            "{\"excludedFromResults\": 1}", "{\"conditionalMandatory\": \"false\"}",
            "{\"autoPopulateBooleanResult\": true}", "{\"autoPopulateBooleanResult\": \"not-a-uuid\"}",
            "{\"promptChoices\": {}}", "{\"promptChoices\": [1]}", "{\"promptChoices\": [{}]}",
            "{\"promptChoices\": [{\"code\": \" \"}]}", "{\"promptChoices\": [{\"code\": 5}]}",
            "{\"promptChoices\": [{\"code\": \"P\", \"children\": {}}]}",
            "{\"promptChoices\": [{\"code\": \"P\", \"children\": [\"Months\"]}]}",
            "{\"promptChoices\": [{\"code\": \"P\", \"children\": [{\"label\": \"Months\", \"minValue\": \"one\"}]}]}",
            "{\"promptChoices\": [{\"code\": \"P\", \"children\": [{\"label\": \"Months\", \"maxValue\": true}]}]}",
            "{\"childResultDefinitions\": {}}", "{\"childResultDefinitions\": [\"x\"]}",
            "{\"childResultDefinitions\": [{\"ruleType\": \"optional\"}]}",
            "{\"childResultDefinitions\": [{\"code\": \" \", \"ruleType\": \"optional\"}]}",
            "{\"promptChoices\": [{\"code\": \"P\", \"fixedList\": {}}]}",
            "{\"promptChoices\": [{\"code\": \"P\", \"fixedList\": [1]}]}",
            "{\"promptChoices\": [{\"code\": \"P\", \"type\": \"ONEOF\", \"children\": [{\"code\": \"C\", \"fixedList\": {}}]}]}",
            "{\"promptChoices\": [{\"code\": \"P\", \"type\": \"ONEOF\", \"children\": [{\"code\": \"C\", \"fixedList\": [1]}]}]}",
            "{\"promptChoices\": [{\"code\": \"P\", \"type\": \"ONEOF\", \"children\": [{\"code\": \"C\", \"durationSequence\": \"two\"}]}]}",
            "{\"promptChoices\": [{\"code\": \"P\", \"type\": \"ONEOF\", \"children\": [{\"code\": \"C\", \"children\": {}}]}]}",
            "{\"promptChoices\": [{\"code\": \"P\", \"type\": \"ONEOF\", \"children\": [{\"code\": \"C\", \"children\": [{\"label\": \"Weeks\", \"minValue\": \"one\"}]}]}]}",
            "{\"promptChoices\": [{\"code\": \"P\", \"durationSequence\": \"two\"}]}",
            "{\"promptChoices\": [{\"code\": \"P\", \"durationSequence\": 1.5}]}"})
        void an_answer_failing_the_response_checks_should_fail(final String body) {
            answer(okJson(body.startsWith("{") && !body.contains("resultDefinitionId")
                    ? "{\"resultDefinitionId\": \"" + PARENT + "\", " + body.substring(1) : body));

            assertFailure(CpDependencyException.Kind.BAD_RESPONSE);
        }

        @ParameterizedTest
        @ValueSource(strings = {"\"x\"", "[2]", "[\"40000000-0000-4000-8000-000000000001\"]"})
        void a_child_definitions_child_result_codes_should_not_be_read(final String codes) {
            answer(okJson("{\"resultDefinitionId\": \"" + PARENT + "\", \"childResultDefinitions\": [{\"code\": \""
                    + CHILD + "\", \"ruleType\": \"oneOf\", \"childResultCodes\": " + codes + "}]}"));

            assertThat(submitRead().childResultDefinitions()).extracting(NotepadDefinition.ChildDefinition::code)
                    .containsExactly(CHILD.toString());
        }

        @Test
        void a_one_ofs_children_should_carry_their_component_type_fixed_list_units_future_date_and_multiple_allowed() {
            answer(okJson("{\"resultDefinitionId\": \"" + PARENT + "\", \"promptChoices\": [{\"code\": \""
                    + ROOM_PROMPT + "\", \"promptRef\": \"reason\", \"type\": \"ONEOF\", \"children\": ["
                    + "{\"code\": \"C1\", \"promptRef\": \"refList\", \"label\": \"List\", \"type\": \"TXT\","
                    + " \"componentType\": \"FIXL\", \"fixedList\": [\"First\", \"Second\"]},"
                    + " {\"code\": \"C2\", \"promptRef\": \"refPeriod\", \"label\": \"Period\", \"type\": \"DURATION\","
                    + " \"multipleAllowed\": true, \"durationSequence\": \"2\", \"children\": [{\"label\": \"Weeks\","
                    + " \"minValue\": \"1\", \"maxValue\": \"12\"}]},"
                    + " {\"code\": \"C3\", \"promptRef\": \"refDate\", \"label\": \"Date\", \"type\": \"DATE\","
                    + " \"futureDate\": true}]}]}"));

            assertThat(submitRead().promptChoices().getFirst().children()).containsExactly(
                    new NotepadDefinition.PromptPart("C1", "refList", "List", "FIXL", null, false, null, null, null, null,
                            List.of("First", "Second"), false, false, null, List.of()),
                    new NotepadDefinition.PromptPart("C2", "refPeriod", "Period", "DURATION", null, false, null, null,
                            null, null, List.of(), true, false, 2, List.of(new NotepadDefinition.PromptPart(null, null,
                                    "Weeks", null, null, false, null, null, "1", "12"))),
                    new NotepadDefinition.PromptPart("C3", "refDate", "Date", "DATE", null, false, null, null, null, null,
                            List.of(), false, true, null, List.of()));
        }

        @Test
        void a_one_ofs_childs_value_bounds_should_be_read_as_sent_like_a_prompt_choices() {
            answer(okJson("{\"resultDefinitionId\": \"" + PARENT + "\", \"promptChoices\": [{\"code\": \""
                    + ROOM_PROMPT + "\", \"promptRef\": \"reason\", \"type\": \"ONEOF\", \"minValue\": \"today\","
                    + " \"children\": [{\"code\": \"C1\", \"promptRef\": \"refDate\", \"label\": \"Date\","
                    + " \"type\": \"DATE\", \"minValue\": \"today\", \"maxValue\": 20991231}]}]}"));

            final NotepadDefinition.PromptChoice choice = submitRead().promptChoices().getFirst();

            assertThat(choice.minValue()).isEqualTo("today");
            assertThat(choice.children()).singleElement().satisfies(child -> {
                assertThat(child.minValue()).isEqualTo("today");
                assertThat(child.maxValue()).isEqualTo("20991231");
            });
        }

        @Test
        void the_parts_of_a_name_and_address_should_carry_no_one_of_fields() {
            answer(okJson("{\"resultDefinitionId\": \"" + PARENT + "\", \"promptChoices\": [{\"code\": \""
                    + ADDRESS_PROMPT + "\", \"promptRef\": \"addr\", \"type\": \"NAMEADDRESS\", \"children\": ["
                    + "{\"code\": \"" + ADDRESS_PROMPT + "\", \"promptRef\": \"addrLine1\", \"type\": \"TXT\","
                    + " \"componentType\": \"FIXL\", \"fixedList\": {}, \"futureDate\": true}]}]}"));

            assertThat(submitRead().promptChoices().getFirst().children()).singleElement().satisfies(part -> {
                assertThat(part.type()).isEqualTo("TXT");
                assertThat(part.fixedList()).isEmpty();
                assertThat(part.futureDate()).isFalse();
            });
        }

        @Test
        void bounds_a_duration_sequence_and_lists_sent_as_json_null_should_be_read_as_none() {
            answer(okJson("{\"resultDefinitionId\": \"" + PARENT + "\", \"promptChoices\": [{\"code\": \""
                    + ROOM_PROMPT + "\", \"promptRef\": \"HCROOM\", \"type\": \"INT\", \"minLength\": null,"
                    + " \"maxLength\": null, \"minValue\": null, \"maxValue\": null, \"durationSequence\": null,"
                    + " \"fixedList\": null}], \"childResultDefinitions\": [{\"code\": \"" + CHILD
                    + "\", \"ruleType\": \"optional\", \"childResultCodes\": null}]}"));

            final NotepadDefinition definition = submitRead();

            assertThat(definition.promptChoices()).singleElement().satisfies(choice -> {
                assertThat(choice.minLength()).isNull();
                assertThat(choice.maxLength()).isNull();
                assertThat(choice.minValue()).isNull();
                assertThat(choice.maxValue()).isNull();
                assertThat(choice.durationSequence()).isNull();
                assertThat(choice.fixedList()).isEmpty();
            });
            assertThat(definition.childResultDefinitions()).extracting(NotepadDefinition.ChildDefinition::code)
                    .containsExactly(CHILD.toString());
        }

        @ParameterizedTest
        @ValueSource(ints = {401, 403})
        void a_refusal_should_be_access_denied(final int status) {
            answer(aResponse().withStatus(status));

            assertFailure(CpDependencyException.Kind.ACCESS_DENIED);
        }

        @ParameterizedTest
        @ValueSource(ints = {408, 429, 503, 504})
        void no_answer_after_the_retries_should_be_unavailable(final int status) {
            answer(aResponse().withStatus(status));

            assertFailure(CpDependencyException.Kind.UNAVAILABLE);
            assertThat(reads("BWTD")).isEqualTo(ATTEMPTS);
        }

        @Test
        void a_reset_after_the_retries_should_be_unavailable() {
            answer(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER));

            assertFailure(CpDependencyException.Kind.UNAVAILABLE);
            assertThat(reads("BWTD")).isEqualTo(ATTEMPTS);
        }

        @Test
        void an_answer_after_a_retry_should_be_read() {
            WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).inScenario("retry").whenScenarioStateIs(Scenario.STARTED)
                    .willReturn(aResponse().withStatus(503)).willSetStateTo("answered"));
            WIREMOCK.stubFor(get(urlPathEqualTo(PATH)).inScenario("retry").whenScenarioStateIs("answered")
                    .willReturn(okJson(BODY)));

            assertThat(submitRead().resultDefinitionId()).isEqualTo(PARENT);
            assertThat(reads("BWTD")).isEqualTo(2);
        }

        @ParameterizedTest
        @ValueSource(ints = {400, 404, 500})
        void any_other_error_should_fail(final int status) {
            answer(aResponse().withStatus(status));

            assertFailure(CpDependencyException.Kind.BAD_RESPONSE);
        }

        @Test
        void an_answer_with_no_body_should_fail() {
            answer(aResponse().withStatus(200));

            assertFailure(CpDependencyException.Kind.BAD_RESPONSE);
        }

        @Test
        void the_pipelines_client_should_refuse_the_submit_read() {
            assertThatThrownBy(() -> notepad.definition("BWTD", ON, CALLER)).isInstanceOf(IllegalStateException.class);
            assertThat(reads("BWTD")).isZero();
        }

        @Test
        void the_submit_client_should_refuse_the_pipelines_single_read() {
            assertThatThrownBy(() -> submitClient.definition("BWTD", ON, SUBMITTER))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(reads("BWTD")).isZero();
        }

        @Test
        void the_submit_client_should_refuse_the_pipelines_held_reads() {
            assertThatThrownBy(() -> submitClient.definitions(BULK, List.of("BWTD"), ON, SUBMITTER, Long.MAX_VALUE))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(reads("BWTD")).isZero();
        }
    }
}

package uk.gov.hmcts.cp.bulkresulting.cp;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultDefinition;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ResultDefinitions;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.template.NotepadDefinition;
import uk.gov.hmcts.cp.bulkresulting.template.port.NotepadDefinitions;

/**
 * Reference data's notepad parse, {@code referencedata.notepad.parse-result-definition}, for the save
 * (004 contracts/consumed-apis.md, Reference data; the same call as 003's call 7):
 * {@code GET /definition?originalText={shortCode}&orderedDate={date}&hearingJurisdiction=MAGISTRATES}
 * as the submitter, with no correlation id, on the pipeline's timeouts and never retried here; the
 * result is classified by FR-034's query column ({@link PipelineQueryHttp}). It is the answer the
 * hearing user interface builds its result form from, so the draft's prompt types are the form's.
 *
 * <p>Only the fields the draft needs are read: {@code resultDefinitionId}, {@code resultDefinitionGroup},
 * the prompt choices' {@code code}, {@code promptRef}, {@code label}, {@code type},
 * {@code componentType}, {@code hidden} and {@code children[].promptRef}, and the child definitions'
 * {@code code} and {@code ruleType}. An answer whose {@code resultDefinitionId} is absent or null is
 * reference data finding no definition for the short code on the date. A 2xx that is not an object, a
 * {@code resultDefinitionId}, prompt choice {@code code} or child definition {@code code} that is not a
 * canonical 8-4-4-4-12 hexadecimal UUID, a list that is not an array of objects, a prompt choice with
 * no code or type, a child of a choice with no {@code promptRef}, or a child definition with no code or
 * rule type is unreadable.</p>
 *
 * <p>{@link #definitions} reads each short code once per batch on this instance while the answer is
 * held: a usable answer (with or without a definition) is held in memory by batch, short code and date
 * for the back-off budget, and hearings of the batch asking at once share the one call; a restart, an
 * eviction or another instance reads again. A failed read is not held, so the next run asks again; a
 * read that ends in an unexpected exception is unreadable for every caller sharing it, and is not held
 * either; an interrupted read is unavailable ({@code failure=interrupted}). The short codes not yet held
 * are read in parallel, on virtual threads, at most the Common Platform parallelism at once across the
 * whole instance (one limit shared by every worker), so a save with no more uncached short codes than
 * that spends about one query's time on reference data. A caller waits for each answer only until its
 * answer-by time: an answer not in by then is unavailable ({@code failure=deadline}), so the run backs
 * off with time left to write; the read goes on, and a usable answer is held for the next run. Once a
 * short code's answer, in template order, has failed, the call still waits (to the same time) for the
 * reads it started itself before giving that failure; shared reads are never cancelled.
 * {@link #definition} is the single uncached call.</p>
 */
public class NotepadDefinitionsClient implements ResultDefinitions, NotepadDefinitions {

    /** The dependency's short name, for the log and the call hook. */
    public static final String DEPENDENCY = "referencedata";
    private static final String OPERATION = "referencedata.notepad.parse-result-definition";
    private static final String PATH = "/referencedata-query-api/query/api/rest/referencedata/definition";
    private static final String TYPE = "application/vnd.referencedata.notepad.parse-result-definition+json";
    private static final String JURISDICTION = "MAGISTRATES";
    private static final String CODE = "code";
    private static final long MAX_HELD = 10_000;
    private static final String DEFINITION_ID = "resultDefinitionId";
    private static final String DEADLINE = "failure=deadline";
    private static final String INTERRUPTED = "failure=interrupted";
    private static final Pattern CANONICAL_UUID = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Logger LOGGER = LoggerFactory.getLogger(NotepadDefinitionsClient.class);

    private final PipelineQueryHttp http;
    private final Cache<Key, CompletableFuture<QueryResult<Optional<ResultDefinition>>>> answers;
    private final Semaphore permits;
    private final Optional<CpHttpClient> submitHttp;

    /**
     * Creates the client, telling the call hook of each attempt.
     *
     * @param baseUrl        {@code CP_BASE_URL}
     * @param connectTimeout the connect timeout
     * @param readTimeout    the read timeout
     * @param observer       the call hook
     * @param hold           how long a usable answer is held for its batch (the back-off budget)
     * @param ticker         the hold's time source
     * @param parallelism    the most reads under way at once on this instance
     */
    public NotepadDefinitionsClient(final String baseUrl, final Duration connectTimeout, final Duration readTimeout,
                                    final CallObserver observer, final Duration hold, final Ticker ticker,
                                    final int parallelism) {
        if (parallelism <= 0) {
            throw new IllegalArgumentException("parallelism must be at least 1");
        }
        this.http = new PipelineQueryHttp(baseUrl, connectTimeout, readTimeout, DEPENDENCY, "save", observer);
        this.answers = Caffeine.newBuilder().ticker(ticker).expireAfterWrite(hold).maximumSize(MAX_HELD).build();
        this.permits = new Semaphore(parallelism);
        this.submitHttp = Optional.empty();
    }

    /**
     * Creates the submit's client (003 consumed read 7): it serves only
     * {@link #definition(String, LocalDate, CallerContext)}, sent through the Common Platform HTTP client
     * (its timeouts and retries, the caller's correlation id when sent); it has no pipeline transport,
     * hold or limit.
     *
     * @param http the Common Platform HTTP client
     */
    public NotepadDefinitionsClient(final CpHttpClient http) {
        this.http = null;
        this.answers = null;
        this.permits = null;
        this.submitHttp = Optional.of(http);
    }

    @Override
    public QueryResult<Map<String, ResultDefinition>> definitions(final UUID bulkId, final List<String> shortCodes,
                                                                  final LocalDate on, final UUID submitterId,
                                                                  final long answerByNanos) {
        // Every short code not yet held starts reading at once; the answers are then taken in template order.
        final Map<Key, Pending> pending = new LinkedHashMap<>();
        shortCodes.stream().distinct().map(shortCode -> new Key(bulkId, shortCode, on))
                .forEach(key -> pending.put(key, held(key, submitterId)));
        final Map<String, ResultDefinition> definitions = new LinkedHashMap<>();
        QueryResult<Map<String, ResultDefinition>> failed = null;
        for (final Map.Entry<Key, Pending> entry : pending.entrySet()) {
            if (failed == null) {
                waiting(entry.getKey().shortCode());
                final QueryResult<Optional<ResultDefinition>> read = await(entry.getValue().answer(), answerByNanos);
                if (read instanceof QueryResult.Ok<Optional<ResultDefinition>> ok) {
                    ok.value().ifPresent(definition -> definitions.put(entry.getKey().shortCode(), definition));
                } else {
                    failed = failure(read);
                }
            } else if (entry.getValue().started()) {
                // A read this call started is waited for, to the answer-by time only (and held if usable).
                waiting(entry.getKey().shortCode());
                await(entry.getValue().answer(), answerByNanos);
            }
        }
        return failed == null ? new QueryResult.Ok<>(Map.copyOf(definitions)) : failed;
    }

    /**
     * One notepad read, uncached.
     *
     * @param shortCode   the short code, sent as {@code originalText}
     * @param orderedDate the date the definition must be valid on
     * @param submitterId the submitter, sent as {@code CJSCPPUID}
     * @return the definition, empty when reference data has none for the short code on the date, or why
     *         there is no answer
     */
    public QueryResult<Optional<ResultDefinition>> definition(final String shortCode, final LocalDate orderedDate,
                                                              final UUID submitterId) {
        final Map<String, String> query = new LinkedHashMap<>();
        query.put("originalText", shortCode);
        query.put("orderedDate", orderedDate.toString());
        query.put("hearingJurisdiction", JURISDICTION);
        return http.get(OPERATION, http.uri(PATH, query), TYPE, submitterId, NotepadDefinitionsClient::read);
    }

    /**
     * One notepad read for the submit's template checks, as the submitter (003 consumed read 7).
     *
     * @param shortCode the short code, sent as {@code originalText}
     * @param on        the hearing date, sent as {@code orderedDate}
     * @param caller    the submitter
     * @return the definition; one that names none when reference data could not resolve the short code
     */
    @Override
    public NotepadDefinition definition(final String shortCode, final LocalDate on, final CallerContext caller) {
        submitHttp.orElseThrow(() -> new IllegalStateException("The pipeline's notepad client serves no submit read"));
        return NotepadDefinition.none();
    }

    /**
     * The batch's held answer, or a read of it started on a virtual thread, which callers asking meanwhile
     * share. The read's future is always completed, whatever the read or its start throws, so no caller
     * waits forever.
     */
    // A failed start, of whatever kind, must complete the shared future before it is rethrown.
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private Pending held(final Key key, final UUID submitterId) {
        final CompletableFuture<QueryResult<Optional<ResultDefinition>>> mine = new CompletableFuture<>();
        final CompletableFuture<QueryResult<Optional<ResultDefinition>>> theirs = answers.asMap().putIfAbsent(key, mine);
        final Pending pending;
        if (theirs == null) {
            try {
                start(() -> fetch(key, submitterId, mine));
            } catch (final Throwable notStarted) {
                try {
                    answers.asMap().remove(key, mine);
                } finally {
                    mine.completeExceptionally(notStarted);
                }
                throw notStarted;
            }
            pending = new Pending(mine, true);
        } else {
            joined();
            pending = new Pending(theirs, false);
        }
        return pending;
    }

    /**
     * Told just before the caller waits for a short code's answer; does nothing here.
     *
     * @param shortCode the short code whose answer is waited for
     */
    protected void waiting(final String shortCode) {
        // A seam for tests that must know the caller has reached its wait for a given answer.
    }

    /** Told when a caller shares a read another caller started, or a held answer; does nothing here. */
    protected void joined() {
        // A seam for tests that must know every caller shares one read before letting it end.
    }

    /**
     * Starts one read on its own virtual thread.
     *
     * @param read the read
     */
    protected void start(final Runnable read) {
        Thread.ofVirtual().name("notepad-read").start(read);
    }

    /** One read for the hold, under the instance's limit; only a usable answer stays held. */
    // Any failure of the read, expected or not, must complete the shared future, so none is let escape.
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private void fetch(final Key key, final UUID submitterId,
                       final CompletableFuture<QueryResult<Optional<ResultDefinition>>> mine) {
        QueryResult<Optional<ResultDefinition>> result = null;
        try {
            permits.acquire();
            try {
                result = definition(key.shortCode(), key.on(), submitterId);
            } finally {
                permits.release();
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            result = new QueryResult.Unavailable<>(INTERRUPTED);
        } catch (final RuntimeException unexpected) {
            LOGGER.warn("Dependency {} notepad answer could not be read: {}", DEPENDENCY,
                    unexpected.getClass().getSimpleName());
        } finally {
            complete(key, mine, result);
        }
    }

    /** Completes a read's future; only a usable answer stays held. */
    private void complete(final Key key, final CompletableFuture<QueryResult<Optional<ResultDefinition>>> mine,
                          final QueryResult<Optional<ResultDefinition>> result) {
        try {
            if (!(result instanceof QueryResult.Ok)) {
                // Removed before completing, so only the callers already waiting share the failure.
                answers.asMap().remove(key, mine);
            }
        } finally {
            if (result == null) {
                mine.completeExceptionally(new IllegalStateException("The notepad read ended with no answer"));
            } else {
                mine.complete(result);
            }
        }
    }

    /**
     * A read's answer, waited for until the answer-by time: one not in by then is unavailable
     * ({@code failure=deadline}), an interrupted wait is unavailable ({@code failure=interrupted}, the flag
     * kept), and one that ended with no answer is unreadable.
     */
    private static QueryResult<Optional<ResultDefinition>> await(
            final CompletableFuture<QueryResult<Optional<ResultDefinition>>> read, final long answerByNanos) {
        QueryResult<Optional<ResultDefinition>> answer;
        try {
            answer = read.get(Math.max(0, answerByNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (final TimeoutException late) {
            answer = new QueryResult.Unavailable<>(DEADLINE);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            answer = new QueryResult.Unavailable<>(INTERRUPTED);
        } catch (final ExecutionException noAnswer) {
            answer = new QueryResult.Unreadable<>();
        }
        return answer;
    }

    // The unreadable and usable cases name their pattern variables for the exhaustive switch; they carry nothing.
    @SuppressWarnings("PMD.UnusedLocalVariable")
    private static <T> QueryResult<T> failure(final QueryResult<?> read) {
        return switch (read) {
            case QueryResult.Refused<?> refused -> new QueryResult.Refused<>(refused.status());
            case QueryResult.Unavailable<?> unavailable -> new QueryResult.Unavailable<>(unavailable.detail());
            case QueryResult.Rejected<?> rejected -> new QueryResult.Rejected<>(rejected.status());
            case QueryResult.Unreadable<?> unreadable -> new QueryResult.Unreadable<>();
            case QueryResult.Ok<?> ok -> throw new IllegalArgumentException("A usable answer is not a failure");
        };
    }

    /**
     * Reads a notepad answer into the fields the draft needs.
     *
     * @param body the answer
     * @return the definition, or empty when the answer names none
     * @throws UnreadableAnswerException for an answer lacking what the draft needs
     */
    public static Optional<ResultDefinition> read(final JsonNode body) {
        if (!body.isObject()) {
            throw new UnreadableAnswerException();
        }
        final JsonNode id = body.get(DEFINITION_ID);
        final Optional<ResultDefinition> definition;
        if (id == null || id.isNull()) {
            definition = Optional.empty();
        } else {
            definition = Optional.of(new ResultDefinition(uuid(body, DEFINITION_ID),
                    text(body, "resultDefinitionGroup"),
                    array(body, "promptChoices").stream().map(NotepadDefinitionsClient::choice).toList(),
                    array(body, "childResultDefinitions").stream().map(child -> new ResultDefinition.Child(
                            uuid(child, CODE), required(child, "ruleType"))).toList()));
        }
        return definition;
    }

    private static ResultDefinition.PromptChoice choice(final JsonNode choice) {
        return new ResultDefinition.PromptChoice(uuid(choice, CODE), text(choice, "promptRef"),
                text(choice, "label"), required(choice, "type"), text(choice, "componentType"),
                JsonFields.isTrue(choice, "hidden"),
                array(choice, "children").stream().map(child -> required(child, "promptRef")).toList());
    }

    private static String text(final JsonNode node, final String field) {
        return JsonFields.text(node, field).orElse(null);
    }

    /** A field the draft cannot be written without: absent, null or blank is an unreadable answer. */
    private static String required(final JsonNode node, final String field) {
        return JsonFields.text(node, field).orElseThrow(UnreadableAnswerException::new);
    }

    /** A field absent or null is empty; present, it must be an array of objects. */
    private static List<JsonNode> array(final JsonNode node, final String field) {
        final JsonNode value = node.get(field);
        if (value != null && !value.isNull() && !value.isArray()) {
            throw new UnreadableAnswerException();
        }
        final List<JsonNode> items = JsonFields.array(node, field);
        if (items.stream().anyMatch(item -> !item.isObject())) {
            throw new UnreadableAnswerException();
        }
        return items;
    }

    /** A UUID in its canonical 8-4-4-4-12 hexadecimal form, either case; any other form is unreadable. */
    private static UUID uuid(final JsonNode node, final String field) {
        final JsonNode value = node.get(field);
        if (value == null || !value.isString() || !CANONICAL_UUID.matcher(value.asString()).matches()) {
            throw new UnreadableAnswerException();
        }
        return UUID.fromString(value.asString());
    }

    /** A short code's answer as this call waits for it, and whether this call started its read. */
    private record Pending(CompletableFuture<QueryResult<Optional<ResultDefinition>>> answer, boolean started) {
    }

    /** What a held answer is for: one short code of one batch on its date. */
    private record Key(UUID bulkId, String shortCode, LocalDate on) {
    }
}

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
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultDefinition;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ResultDefinitions;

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
 * {@code resultDefinitionId} that is blank or not a UUID, a list that is not an array of objects, a
 * prompt choice with no code or type, a child of a choice with no {@code promptRef}, or a child
 * definition with no code or rule type is unreadable.</p>
 *
 * <p>{@link #definitions} reads each short code once per batch on this instance while the answer is
 * held: a usable answer (with or without a definition) is held in memory by batch, short code and date
 * for the back-off budget, and hearings of the batch asking at once share the one call; a restart, an
 * eviction or another instance reads again. A failed read is not held, so the next run asks again; a
 * read that ends in an unexpected exception is unreadable for every caller sharing it, and is not held
 * either. The short codes of one call not yet held are read in parallel, on virtual threads, at most the
 * Common Platform parallelism at once, so a save with no more uncached short codes than that spends
 * about one query's time on reference data. {@link #definition} is the single uncached call.</p>
 */
public class NotepadDefinitionsClient implements ResultDefinitions {

    /** The dependency's short name, for the log and the call hook. */
    public static final String DEPENDENCY = "referencedata";
    private static final String OPERATION = "referencedata.notepad.parse-result-definition";
    private static final String PATH = "/referencedata-query-api/query/api/rest/referencedata/definition";
    private static final String TYPE = "application/vnd.referencedata.notepad.parse-result-definition+json";
    private static final String JURISDICTION = "MAGISTRATES";
    private static final String CODE = "code";
    private static final long MAX_HELD = 10_000;
    private static final String DEFINITION_ID = "resultDefinitionId";
    private static final Logger LOGGER = LoggerFactory.getLogger(NotepadDefinitionsClient.class);

    private final PipelineQueryHttp http;
    private final Cache<Key, CompletableFuture<QueryResult<Optional<ResultDefinition>>>> answers;
    private final int parallelism;

    /**
     * Creates the client, telling the call hook of each attempt.
     *
     * @param baseUrl        {@code CP_BASE_URL}
     * @param connectTimeout the connect timeout
     * @param readTimeout    the read timeout
     * @param observer       the call hook
     * @param hold           how long a usable answer is held for its batch (the back-off budget)
     * @param ticker         the hold's time source
     * @param parallelism    the most short codes of one call read at once
     */
    public NotepadDefinitionsClient(final String baseUrl, final Duration connectTimeout, final Duration readTimeout,
                                    final CallObserver observer, final Duration hold, final Ticker ticker,
                                    final int parallelism) {
        if (parallelism <= 0) {
            throw new IllegalArgumentException("parallelism must be at least 1");
        }
        this.http = new PipelineQueryHttp(baseUrl, connectTimeout, readTimeout, DEPENDENCY, "save", observer);
        this.answers = Caffeine.newBuilder().ticker(ticker).expireAfterWrite(hold).maximumSize(MAX_HELD).build();
        this.parallelism = parallelism;
    }

    @Override
    public QueryResult<Map<String, ResultDefinition>> definitions(final UUID bulkId, final List<String> shortCodes,
                                                                  final LocalDate on, final UUID submitterId) {
        final Semaphore permits = new Semaphore(parallelism);
        // Every short code not yet held starts reading at once; the answers are then taken in template order.
        final Map<Key, CompletableFuture<QueryResult<Optional<ResultDefinition>>>> pending = new LinkedHashMap<>();
        shortCodes.stream().distinct().map(shortCode -> new Key(bulkId, shortCode, on))
                .forEach(key -> pending.put(key, held(key, submitterId, permits)));
        final Map<String, ResultDefinition> definitions = new LinkedHashMap<>();
        QueryResult<Map<String, ResultDefinition>> failed = null;
        for (final Map.Entry<Key, CompletableFuture<QueryResult<Optional<ResultDefinition>>>> entry
                : pending.entrySet()) {
            final QueryResult<Optional<ResultDefinition>> read = answer(entry.getValue());
            if (read instanceof QueryResult.Ok<Optional<ResultDefinition>> ok) {
                ok.value().ifPresent(definition -> definitions.put(entry.getKey().shortCode(), definition));
            } else {
                failed = failure(read);
                break;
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
     * The batch's held answer, or a read of it started on a virtual thread, which callers asking meanwhile
     * share. The read's future is always completed, whatever the read throws, so no caller waits forever.
     */
    private CompletableFuture<QueryResult<Optional<ResultDefinition>>> held(final Key key, final UUID submitterId,
                                                                            final Semaphore permits) {
        final CompletableFuture<QueryResult<Optional<ResultDefinition>>> mine = new CompletableFuture<>();
        final CompletableFuture<QueryResult<Optional<ResultDefinition>>> theirs = answers.asMap().putIfAbsent(key, mine);
        if (theirs == null) {
            Thread.ofVirtual().name("notepad-read").start(() -> fetch(key, submitterId, permits, mine));
        }
        return theirs == null ? mine : theirs;
    }

    /** One read for the hold; only a usable answer stays held. */
    // Any failure of the read, expected or not, must complete the shared future, so none is let escape.
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private void fetch(final Key key, final UUID submitterId, final Semaphore permits,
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
        } catch (final RuntimeException unexpected) {
            LOGGER.warn("Dependency {} notepad answer could not be read: {}", DEPENDENCY,
                    unexpected.getClass().getSimpleName());
        } finally {
            if (!(result instanceof QueryResult.Ok)) {
                // Removed before completing, so only the callers already waiting share the failure.
                answers.asMap().remove(key, mine);
            }
            if (result == null) {
                mine.completeExceptionally(new IllegalStateException("The notepad read ended with no answer"));
            } else {
                mine.complete(result);
            }
        }
    }

    /** A read's answer; one that ended with no answer is unreadable. */
    private static QueryResult<Optional<ResultDefinition>> answer(
            final CompletableFuture<QueryResult<Optional<ResultDefinition>>> read) {
        final QueryResult<Optional<ResultDefinition>> unreadable = new QueryResult.Unreadable<>();
        return read.handle((result, failure) -> failure == null && result != null ? result : unreadable).join();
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

    private static UUID uuid(final JsonNode node, final String field) {
        return JsonFields.uuid(node, field).orElseThrow(UnreadableAnswerException::new);
    }

    /** What a held answer is for: one short code of one batch on its date. */
    private record Key(UUID bulkId, String shortCode, LocalDate on) {
    }
}

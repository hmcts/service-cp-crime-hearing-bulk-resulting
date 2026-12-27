package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.reconcile.HearingReadKey;
import uk.gov.hmcts.cp.bulkresulting.reconcile.HearingRecordReader;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReadOutcome;

/**
 * Reconcile's reads of hearing's record, as the batch's submitter (006 contracts/consumed-apis.md;
 * FR-011, FR-012): {@code get-share-result-v2} and {@code get-draft-result-v2} for the batch's hearing
 * date, through reconcile's own instance of 004's {@link HearingReadClient} (its own connect and read
 * timeouts, one attempt, no correlation id, 004's parsers), which is not a {@code HearingQueries} bean.
 *
 * <p>The client's result is mapped to a {@link ReadOutcome} and judged by the core, not here: the raw
 * share lines, the draft's classification, a refusal (401, 403), or a failed read (anything else that
 * is not a readable 2xx). Each failed or refused read writes 006's one WARN line, {@code hearing read
 * failed}, with the batch (its {@code batchRef} where the bulkId is withheld), the hearing, the
 * operation, the status or failure kind and the elapsed time in the MDC, never a body or a user id;
 * 004's client writes its own line too. A read interrupted as the run ends (its thread interrupted)
 * writes no line, neither 006's nor 004's, and 004's client tells the call hook nothing: the run abandons
 * it, and it says nothing about hearing.</p>
 */
public class ReconcileHearingReader implements HearingRecordReader {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReconcileHearingReader.class);
    private static final String SHARE = "hearing.get-share-result-v2";
    private static final String DRAFT = "hearing.get-draft-result-v2";

    private final HearingReadClient client;

    /**
     * Creates the reader over its own hearing read client.
     *
     * @param baseUrl        {@code CP_BASE_URL}
     * @param connectTimeout reconcile's connect timeout
     * @param readTimeout    reconcile's read timeout
     * @param observer       004's call hook
     */
    public ReconcileHearingReader(final String baseUrl, final Duration connectTimeout, final Duration readTimeout,
                                  final CallObserver observer) {
        this.client = new HearingReadClient(baseUrl, connectTimeout, readTimeout, observer);
    }

    @Override
    public ReadOutcome readShare(final HearingReadKey key) {
        return read(key, SHARE, () -> client.shareResult(key.hearingId(), key.hearingDate(), key.createdBy()),
                ReconcileHearingReader::shareLines);
    }

    @Override
    public ReadOutcome readDraft(final HearingReadKey key) {
        return read(key, DRAFT, () -> client.draft(key.hearingId(), key.hearingDate(), key.createdBy()),
                ReadOutcome.DraftAnswer::new);
    }

    private static ReadOutcome shareLines(final List<ShareLine> lines) {
        return new ReadOutcome.ShareLines(lines);
    }

    // Every variant is named so a new one fails to compile; Unreadable carries nothing to use.
    @SuppressWarnings("PMD.UnusedLocalVariable")
    private <T> ReadOutcome read(final HearingReadKey key, final String operation,
                                 final Supplier<QueryResult<T>> query,
                                 final Function<T, ReadOutcome> onAnswer) {
        final long started = System.nanoTime();
        final QueryResult<T> result = query.get();
        final long elapsedMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
        final ReadOutcome outcome = switch (result) {
            case QueryResult.Ok<T> ok -> Objects.requireNonNull(onAnswer.apply(ok.value()), "read outcome");
            case QueryResult.Refused<T> refused -> new ReadOutcome.Refused(refused.status());
            case QueryResult.Unavailable<T> unavailable -> new ReadOutcome.Failed(unavailable.detail());
            case QueryResult.Rejected<T> rejected -> new ReadOutcome.Failed("status=" + rejected.status());
            case QueryResult.Unreadable<T> unreadable -> new ReadOutcome.Failed("failure=unreadable");
        };
        final String failure = switch (outcome) {
            case ReadOutcome.ShareLines lines -> null;
            case ReadOutcome.DraftAnswer draft -> null;
            case ReadOutcome.Refused refused -> "status=" + refused.status();
            case ReadOutcome.Failed failed -> failed.kind();
        };
        // A read interrupted as the run ends is no failure of hearing's: no line, as 005's applier when stopping.
        if (failure != null && !Thread.currentThread().isInterrupted()) {
            logFailure(key, operation, failure, elapsedMs);
        }
        pauseAt(PausePoint.AFTER_READ);
        return outcome;
    }

    private static void logFailure(final HearingReadKey key, final String operation, final String failure,
                                   final long elapsedMs) {
        final Map<String, String> fields = new LinkedHashMap<>();
        if (key.batchRef() == null) {
            fields.put("bulkId", key.bulkId().toString());
        } else {
            fields.put("batchRef", key.batchRef().toString());
        }
        fields.put("hearingId", key.hearingId().toString());
        fields.put("operation", operation);
        fields.put("failure", failure);
        fields.put("elapsedMs", Long.toString(elapsedMs));
        final Map<String, String> before = new LinkedHashMap<>();
        fields.keySet().forEach(name -> before.put(name, MDC.get(name)));
        try {
            fields.forEach(MDC::put);
            LOGGER.warn("hearing read failed: operation={}, failure={}, elapsedMs={}", operation,
                    fields.get("failure"), elapsedMs);
        } finally {
            before.forEach(ReconcileHearingReader::restore);
        }
    }

    private static void restore(final String key, final String value) {
        if (value == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, value);
        }
    }

    /** The points of a read at which a test may pause it. */
    public enum PausePoint {
        /** After the read returned, before its outcome is handed back. */
        AFTER_READ
    }

    /**
     * A test-only pause point: does nothing here, and nothing in the service overrides it, as 004's
     * {@code JdbcHearingRows.pauseAt}. A suite's subclass overrides it to change a row, or pass the
     * cutoff, between a read and the write that acts on it. It is given the point only.
     *
     * @param point where the read is
     */
    protected void pauseAt(final PausePoint point) {
        // No pause in the service: only a test's subclass stalls here.
    }
}

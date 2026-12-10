package uk.gov.hmcts.cp.bulkresulting.cp;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;

/**
 * The bulk business types: the codes of the rota business types reference data marks as bulk
 * resulting, from {@code referencedata.query.rota-business-types} with {@code bulkResulting=true}.
 *
 * <p>Only entries whose own {@code bulkResulting} is the boolean {@code true} count, so a
 * reference data that ignores the filter (every type, none flagged) gives no bulk business type.
 * No bulk business type is a bad response (502). The set is not user specific: it is held for
 * {@link #HOLD} in one entry shared by every user, read as the user whose search finds it missing
 * or expired. A failure is never held.</p>
 */
public class ReferenceDataBulkBusinessTypes implements BulkBusinessTypes {

    /** Short name used in logs and errors. */
    public static final String DEPENDENCY = "referencedata";
    /** How long a read set is held before reference data is read again. */
    public static final Duration HOLD = Duration.ofMinutes(5);

    private static final String PATH = "/referencedata-query-api/query/api/rest/referencedata/rota-business-types";
    private static final String ACCEPT = "application/vnd.referencedata.query.rota-business-types+json";
    private static final String BULK_RESULTING = "bulkResulting";
    private static final String ENTRY = "bulk";
    private static final int HTTP_OK = 200;

    private final CpHttpClient http;
    private final Cache<String, Set<String>> held;

    /**
     * Creates the adapter.
     *
     * @param http   the Common Platform HTTP client
     * @param ticker the time source of the hold
     */
    public ReferenceDataBulkBusinessTypes(final CpHttpClient http, final Ticker ticker) {
        this.http = http;
        this.held = Caffeine.newBuilder().ticker(ticker).expireAfterWrite(HOLD).maximumSize(1).build();
    }

    /**
     * The current bulk business types, read from reference data unless held.
     *
     * @param caller the calling user
     * @return the codes, never empty
     * @throws CpDependencyException when no usable answer arrives or no type is marked
     */
    @Override
    public Set<String> current(final CallerContext caller) {
        return held.get(ENTRY, key -> read(caller));
    }

    private Set<String> read(final CallerContext caller) {
        final Optional<JsonNode> body = http.getJson(DEPENDENCY, http.uri(PATH, Map.of(BULK_RESULTING, "true")),
                ACCEPT, caller);
        final Set<String> codes = body.map(ReferenceDataBulkBusinessTypes::flaggedCodes).orElseGet(Set::of);
        if (codes.isEmpty()) {
            throw new CpDependencyException(DEPENDENCY, CpDependencyException.Kind.BAD_RESPONSE, HTTP_OK,
                    "reference data marks no rota business type as bulk resulting");
        }
        return codes;
    }

    private static Set<String> flaggedCodes(final JsonNode body) {
        return JsonFields.array(body, "rotaBusinessTypes").stream()
                .filter(entry -> JsonFields.isTrue(entry, BULK_RESULTING))
                .map(entry -> JsonFields.text(entry, "typeCode"))
                .flatMap(Optional::stream)
                .collect(Collectors.toUnmodifiableSet());
    }
}

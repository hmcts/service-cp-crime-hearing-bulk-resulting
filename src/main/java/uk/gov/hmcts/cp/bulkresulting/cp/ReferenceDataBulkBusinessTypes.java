package uk.gov.hmcts.cp.bulkresulting.cp;

import com.github.benmanes.caffeine.cache.Ticker;
import java.time.Duration;
import java.util.Set;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;

/**
 * The bulk business types, from reference data's rota business types marked as bulk resulting.
 */
public class ReferenceDataBulkBusinessTypes implements BulkBusinessTypes {

    /** Short name used in logs and errors. */
    public static final String DEPENDENCY = "referencedata";
    /** How long a read set is held before reference data is read again. */
    public static final Duration HOLD = Duration.ofMinutes(5);

    /**
     * Creates the adapter.
     *
     * @param http   the Common Platform HTTP client
     * @param ticker the time source of the hold
     */
    public ReferenceDataBulkBusinessTypes(final CpHttpClient http, final Ticker ticker) {
        // Seam: the read lands with T034.
    }

    @Override
    public Set<String> current(final CallerContext caller) {
        return Set.of();
    }
}

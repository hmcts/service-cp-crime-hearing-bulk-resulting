package uk.gov.hmcts.cp.bulkresulting.batch;

import java.time.LocalDate;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkDraftVersions;

/**
 * Finds no draft version bulk recorded as its own, so every draft hides its hearing. Bound until
 * the ownership record exists and the evidence its writers need is decided (plan.md, Activation of
 * the ownership reader); then the reader over {@code bulk_draft_owner} replaces it.
 */
public class NoBulkDraftVersions implements BulkDraftVersions {

    /**
     * No version is recorded.
     *
     * @param hearingIds the hearings
     * @param day        the hearing day searched
     * @return an empty map
     */
    @Override
    public Map<UUID, Integer> versionsWritten(final Collection<UUID> hearingIds, final LocalDate day) {
        return Map.of();
    }
}

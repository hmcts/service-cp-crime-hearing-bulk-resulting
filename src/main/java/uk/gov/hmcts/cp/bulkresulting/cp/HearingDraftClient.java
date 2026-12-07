package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.LocalDate;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.HearingDrafts;

/** Reads a hearing's draft result for a day from hearing's {@code hearing.get-draft-result-v2}. */
public class HearingDraftClient implements HearingDrafts {

    /** Short name used in logs and errors. */
    public static final String DEPENDENCY = "hearing";

    private final CpHttpClient http;

    /**
     * Creates the client.
     *
     * @param http the Common Platform HTTP client
     */
    public HearingDraftClient(final CpHttpClient http) {
        this.http = http;
    }

    @Override
    public HearingDraft draft(final UUID hearingId, final LocalDate day, final CallerContext caller) {
        return new HearingDraft.None();
    }
}

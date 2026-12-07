package uk.gov.hmcts.cp.bulkresulting.search;

/**
 * What hearing holds as the draft result of one hearing on one day, as far as the search needs to
 * know: no draft, a draft with its version, or a draft that is not bulk's (the compressed form,
 * which carries no version). The draft's content is never read or kept.
 */
public sealed interface HearingDraft permits HearingDraft.None, HearingDraft.Versioned, HearingDraft.NotBulks {

    /** No draft: hearing answered with the hearing's targets. */
    record None() implements HearingDraft {
    }

    /**
     * A draft saved with a version.
     *
     * @param version the draft's top-level version
     */
    record Versioned(int version) implements HearingDraft {
    }

    /** A draft in the compressed form, with no version: never bulk's own. */
    record NotBulks() implements HearingDraft {
    }
}

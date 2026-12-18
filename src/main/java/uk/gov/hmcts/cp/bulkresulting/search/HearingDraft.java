package uk.gov.hmcts.cp.bulkresulting.search;

/**
 * What hearing holds as the draft result of one hearing on one day, as far as the search and the
 * pipeline need to know: no draft (with the day's last version), a draft with its version, or a
 * draft that is not bulk's (the compressed form, which carries no version). The draft's content is
 * never read or kept.
 */
public sealed interface HearingDraft permits HearingDraft.None, HearingDraft.Versioned, HearingDraft.NotBulks {

    /**
     * No draft: hearing answered with the hearing's targets (version 0), or with a draft that has no
     * result lines, which keeps the day's last version (decided 18 Dec 2026).
     *
     * @param version the day's last version, which a save must follow (L)
     */
    record None(int version) implements HearingDraft {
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

package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.util.List;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;

/**
 * One read of hearing's record for reconcile, as the reader returns it (006 contracts/consumed-apis.md,
 * Outcomes of a read): the raw answer, judged by the core, or why there is none.
 */
public sealed interface ReadOutcome permits ReadOutcome.ShareLines, ReadOutcome.DraftAnswer, ReadOutcome.Failed,
        ReadOutcome.Refused {

    /**
     * {@code get-share-result-v2}'s lines, in hearing's order; empty when the day has none.
     *
     * @param lines the lines
     */
    record ShareLines(List<ShareLine> lines) implements ReadOutcome {

        /**
         * Copies the list.
         *
         * @param lines the lines
         */
        public ShareLines {
            lines = List.copyOf(lines);
        }
    }

    /**
     * {@code get-draft-result-v2}'s answer, classified by the shared parser.
     *
     * @param draft the classification
     */
    record DraftAnswer(HearingDraft draft) implements ReadOutcome {
    }

    /**
     * A failed read: a timeout, a transport failure, 408, 429, 5xx, any other non-2xx but 401 and 403,
     * or a 2xx that cannot be read. Never "not shared" or "no draft".
     *
     * @param kind the bounded cause ({@code status=<n>} or {@code failure=<kind>})
     */
    record Failed(String kind) implements ReadOutcome {
    }

    /**
     * Hearing refused the submitter (401 or 403).
     *
     * @param status the status
     */
    record Refused(int status) implements ReadOutcome {
    }
}

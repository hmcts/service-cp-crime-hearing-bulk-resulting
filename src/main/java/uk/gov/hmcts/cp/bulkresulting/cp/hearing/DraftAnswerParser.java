package uk.gov.hmcts.cp.bulkresulting.cp.hearing;

import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.search.HearingDraft;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;

/**
 * Classifies hearing's {@code get-draft-result-v2} answer without reading the draft's content.
 *
 * <ul>
 *     <li>a top-level {@code version} that is a whole number, with {@code resultLines} absent or an
 *     empty object: no draft, with that version as the day's last (an empty draft, as hearing keeps it
 *     once a clerk deletes every result line; decided 18 Dec 2026);</li>
 *     <li>a top-level {@code version} that is a whole number, with result lines: a draft with that
 *     version;</li>
 *     <li>no {@code version}, a string {@code body} and an object {@code __metadata__}: the
 *     compressed form, a draft that is not bulk's;</li>
 *     <li>no {@code version} and a {@code targets} array (possibly empty): no draft;</li>
 *     <li>anything else, including a {@code version} below 0 or at the largest int (one the save's
 *     L + 1 cannot follow): a bad response.</li>
 * </ul>
 */
public final class DraftAnswerParser {

    private static final String DEPENDENCY = "hearing";
    private static final String VERSION = "version";
    private static final String RESULT_LINES = "resultLines";
    private static final int HTTP_OK = 200;

    private DraftAnswerParser() {
    }

    /**
     * Classifies one answer.
     *
     * @param body the answer's body
     * @return no draft, a versioned draft, or a draft that is not bulk's
     * @throws CpDependencyException ({@code BAD_RESPONSE}) for a body of no known shape
     */
    public static HearingDraft classify(final JsonNode body) {
        if (!body.isObject()) {
            throw unusable("a body that is not an object");
        }
        final HearingDraft draft;
        if (body.has(VERSION)) {
            draft = versioned(body.get(VERSION), body.get(RESULT_LINES));
        } else if (body.path("body").isString() && body.path("__metadata__").isObject()) {
            draft = new HearingDraft.NotBulks();
        } else if (body.path("targets").isArray()) {
            draft = new HearingDraft.None(0);
        } else {
            throw unusable("a body of no known shape");
        }
        return draft;
    }

    private static HearingDraft versioned(final JsonNode version, final JsonNode resultLines) {
        if (!version.isIntegralNumber() || !version.canConvertToInt()) {
            throw unusable("a version that is not a whole number");
        }
        // A negative version is never hearing's, and at the largest int the save's L + 1 would overflow.
        if (version.intValue() < 0 || version.intValue() == Integer.MAX_VALUE) {
            throw unusable("a version out of range");
        }
        final boolean empty = resultLines == null || resultLines.isObject() && resultLines.isEmpty();
        return empty ? new HearingDraft.None(version.intValue()) : new HearingDraft.Versioned(version.intValue());
    }

    /**
     * The failure for a body that cannot be classified.
     *
     * @param what what was wrong, with no personal data
     * @return the exception
     */
    public static CpDependencyException unusable(final String what) {
        return new CpDependencyException(DEPENDENCY, CpDependencyException.Kind.BAD_RESPONSE, HTTP_OK,
                "hearing answered the draft read with " + what);
    }
}

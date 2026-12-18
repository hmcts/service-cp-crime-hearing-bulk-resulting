package uk.gov.hmcts.cp.bulkresulting.cp;

import uk.gov.hmcts.cp.bulkresulting.pipeline.SaveCommand;

/**
 * The body of hearing's {@code save-draft-result-v2} (004 contracts/consumed-apis.md, Draft body). Not
 * built yet.
 */
public final class DraftBody {

    private DraftBody() {
    }

    /**
     * Serialises the draft's body.
     *
     * @param command the save
     * @return the JSON body
     */
    public static String json(final SaveCommand command) {
        return "{}";
    }
}

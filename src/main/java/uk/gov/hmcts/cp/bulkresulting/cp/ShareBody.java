package uk.gov.hmcts.cp.bulkresulting.cp;

import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareCommand;

/**
 * The body of hearing's {@code share-days-results} (004 contracts/consumed-apis.md, Share line).
 */
public final class ShareBody {

    private ShareBody() {
    }

    /**
     * Serialises the share's body.
     *
     * @param command the share
     * @return the JSON body
     */
    public static String json(final ShareCommand command) {
        return "{}";
    }
}

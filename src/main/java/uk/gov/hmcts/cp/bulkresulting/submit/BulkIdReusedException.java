package uk.gov.hmcts.cp.bulkresulting.submit;

import java.io.Serial;

/** The {@code bulkId} is kept for another user or other content (409, FR-003); nothing changes. */
public class BulkIdReusedException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    /** Creates the exception. */
    public BulkIdReusedException() {
        super("The bulkId has already been used by another user or with different content");
    }
}

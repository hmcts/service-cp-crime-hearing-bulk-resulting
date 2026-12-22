package uk.gov.hmcts.cp.bulkresulting.submit;

import java.io.Serial;

/** No batch is kept under the {@code bulkId} read (404 {@code BATCH_NOT_FOUND}, FR-026). */
public class BatchNotFoundException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    /** Creates the exception. */
    public BatchNotFoundException() {
        super("No batch has this bulkId");
    }
}

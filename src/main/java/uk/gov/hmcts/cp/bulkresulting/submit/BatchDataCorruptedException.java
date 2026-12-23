package uk.gov.hmcts.cp.bulkresulting.submit;

import java.io.Serial;

/**
 * The stored batch holds data the contract does not define, so it is corrupted and cannot be read
 * (503 {@code BATCH_DATA_CORRUPTED}; 003 FR-028, dev team decision, 22 Dec 2026): a template line with no
 * short code, a template that is not an array, or a status, step, attendance, mode, case id, holder or
 * count the contract does not define. It names the batch's reference ({@code COALESCE(batch_ref,
 * bulk_id)}) and the column only, never a stored value or any other id. A store that cannot be read or
 * times out is {@link BatchStoreUnavailableException} instead.
 */
public class BatchDataCorruptedException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String reference;
    private final String column;
    private final String reason;

    /**
     * Creates the exception.
     *
     * @param reference the batch's reference: its {@code batch_ref}, or its {@code bulkId} when none was
     *                  generated (FR-033a)
     * @param column    the column holding the data, for example {@code bulk_resulting.status}
     * @param reason    why the data cannot be read, naming the column and no stored value
     */
    public BatchDataCorruptedException(final String reference, final String column, final String reason) {
        super("Batch " + reference + " holds data the contract does not define in " + column + ": " + reason);
        this.reference = reference;
        this.column = column;
        this.reason = reason;
    }

    /**
     * The batch's reference.
     *
     * @return its {@code batch_ref}, or its {@code bulkId} when none was generated
     */
    public String getReference() {
        return reference;
    }

    /**
     * The column holding the data.
     *
     * @return the table and column, for example {@code bulk_resulting.status}
     */
    public String getColumn() {
        return column;
    }

    /**
     * Why the data cannot be read.
     *
     * @return the reason, naming the column and no stored value
     */
    public String getReason() {
        return reason;
    }
}

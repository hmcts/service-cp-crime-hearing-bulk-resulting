package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.time.LocalDate;
import java.util.UUID;

/**
 * What a read of hearing's record needs of a row (006 contracts/consumed-apis.md): the hearing, the
 * batch's hearing date and submitter, and the batch as log lines name it. Both {@link UnconfirmedRow} and
 * {@link GiveUpCheckRow} provide it, so one reader serves the UNCONFIRMED rows and the give-up checks.
 */
public interface HearingReadKey {

    /**
     * The batch.
     *
     * @return the bulkId
     */
    UUID bulkId();

    /**
     * The batch's {@code batch_ref}, which replaces the bulkId in logs.
     *
     * @return the reference, or null
     */
    UUID batchRef();

    /**
     * The hearing read.
     *
     * @return the hearing id
     */
    UUID hearingId();

    /**
     * The batch's hearing date: the day read.
     *
     * @return the date
     */
    LocalDate hearingDate();

    /**
     * The batch's submitter: {@code CJSCPPUID} on the read.
     *
     * @return the user id
     */
    UUID createdBy();
}

package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;

/**
 * Everything the batch records (FR-024), handed to the store to take the hearings.
 *
 * @param submission     the submission (bulk id, court centre, date, hearings, template, attendance)
 * @param createdBy      the submitter's user id
 * @param requestHash    what recognises a resend of the same submission (FR-003)
 * @param courtClerk     the submitter's profile
 * @param mode           the template check mode in force
 * @param batchRef       the telemetry reference when the {@code bulkId} is withheld; null otherwise
 * @param caseIdsByHearing each hearing's case ids, in hearing's order
 */
public record NewBatch(Submission submission, UUID createdBy, String requestHash, SubmitterProfile courtClerk,
                       TemplateValidationMode mode, UUID batchRef, Map<UUID, List<UUID>> caseIdsByHearing) {

    /**
     * Checks the fields and copies the map.
     *
     * @param submission       the submission
     * @param createdBy        the submitter
     * @param requestHash      the fingerprint
     * @param courtClerk       the profile
     * @param mode             the mode
     * @param batchRef         the reference, or null
     * @param caseIdsByHearing the case ids
     */
    public NewBatch {
        Objects.requireNonNull(submission, "submission");
        Objects.requireNonNull(createdBy, "createdBy");
        Objects.requireNonNull(requestHash, "requestHash");
        Objects.requireNonNull(courtClerk, "courtClerk");
        Objects.requireNonNull(mode, "mode");
        caseIdsByHearing = Map.copyOf(caseIdsByHearing);
    }
}

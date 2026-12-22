package uk.gov.hmcts.cp.bulkresulting.web;

import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;
import uk.gov.hmcts.cp.bulkresulting.openapi.api.BatchesApi;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchDetail;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchList;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSubmission;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSubmitted;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchReads;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchSubmissionService;

/**
 * {@code POST /batches} (003 FR-001). Unless {@code bulkresulting.submit.enabled} is true the UI stub
 * answers and no hearing is taken: the court consistency and template checks are not built yet, so no
 * deployed environment may take hearings (constitution Principle VI). Either way a submit needs the
 * "Bulk resulting for Enforcement" permission ({@code acl/bulkresulting-rules.drl}).
 *
 * <p>{@code GET /batches/{bulkId}} and {@code GET /batches} (003 FR-026 to FR-028) read the batch store
 * only, for support: no Common Platform call, no placement limit, no defendant data. They are admitted by
 * the "Bulk resulting for Enforcement" permission or to members of the usersgroups group
 * "Second Line Support" ({@code acl/bulkresulting-rules.drl}).</p>
 */
@RestController
public class BatchesController implements BatchesApi {

    private final BatchSubmissionService submissionService;
    private final BatchReads batchReads;

    /**
     * Creates the controller.
     *
     * @param submissionService the submit
     * @param batchReads        the support reads
     */
    public BatchesController(final BatchSubmissionService submissionService, final BatchReads batchReads) {
        this.submissionService = submissionService;
        this.batchReads = batchReads;
    }

    @Override
    // The upper-case parameter names are the header names of the generated 0.3.0 BatchesApi interface.
    @SuppressWarnings({"PMD.FormalParameterNamingConventions", "checkstyle:ParameterName"})
    public ResponseEntity<BatchSubmitted> submitBatch(final String CJSCPPUID, final BatchSubmission batchSubmission,
                                                      final String CPPCLIENTCORRELATIONID) {
        final CallerContext caller = new CallerContext(CJSCPPUID, Optional.ofNullable(CPPCLIENTCORRELATIONID));
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(BatchModelMapper.toSubmitted(
                submissionService.submit(caller, BatchModelMapper.toSubmission(batchSubmission))));
    }

    @Override
    // The upper-case parameter names are the header names of the generated 0.3.0 BatchesApi interface.
    @SuppressWarnings({"PMD.FormalParameterNamingConventions", "checkstyle:ParameterName"})
    public ResponseEntity<BatchDetail> getBatch(final String CJSCPPUID, final UUID bulkId,
                                                final String CPPCLIENTCORRELATIONID) {
        return ResponseEntity.ok(BatchModelMapper.toDetail(batchReads.batch(bulkId)));
    }

    @Override
    // The upper-case parameter names are the header names of the generated 0.3.0 BatchesApi interface.
    @SuppressWarnings({"PMD.FormalParameterNamingConventions", "checkstyle:ParameterName"})
    public ResponseEntity<BatchList> listBatches(final String CJSCPPUID, final UUID court,
                                                 final String CPPCLIENTCORRELATIONID, final Integer days) {
        return ResponseEntity.ok(BatchModelMapper.toList(batchReads.atCourt(court, days)));
    }
}

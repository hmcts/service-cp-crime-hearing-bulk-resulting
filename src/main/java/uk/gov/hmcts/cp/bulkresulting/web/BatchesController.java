package uk.gov.hmcts.cp.bulkresulting.web;

import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;
import uk.gov.hmcts.cp.bulkresulting.openapi.api.BatchesApi;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSubmission;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSubmitted;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchSubmissionService;

/**
 * {@code POST /batches} (003 FR-001). Present only when {@code bulkresulting.submit.enabled} is true:
 * the court consistency and template checks are not built yet, so no deployed environment may take
 * hearings through it (constitution Principle VI). A submit also needs the "Bulk resulting for
 * Enforcement" permission ({@code acl/bulkresulting-rules.drl}); the interim rule does not admit it. The
 * batch reads are not built in this slice; the
 * generated interface answers them 501.
 */
@RestController
@ConditionalOnProperty(prefix = "bulkresulting.submit", name = "enabled", havingValue = "true")
public class BatchesController implements BatchesApi {

    private final BatchSubmissionService submissionService;

    /**
     * Creates the controller.
     *
     * @param submissionService the submit
     */
    public BatchesController(final BatchSubmissionService submissionService) {
        this.submissionService = submissionService;
    }

    @Override
    @SuppressWarnings({"PMD.FormalParameterNamingConventions", "checkstyle:ParameterName"})
    public ResponseEntity<BatchSubmitted> submitBatch(final String CJSCPPUID, final BatchSubmission batchSubmission,
                                                      final String CPPCLIENTCORRELATIONID) {
        final CallerContext caller = new CallerContext(CJSCPPUID, Optional.ofNullable(CPPCLIENTCORRELATIONID));
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(BatchModelMapper.toSubmitted(
                submissionService.submit(caller, BatchModelMapper.toSubmission(batchSubmission))));
    }
}

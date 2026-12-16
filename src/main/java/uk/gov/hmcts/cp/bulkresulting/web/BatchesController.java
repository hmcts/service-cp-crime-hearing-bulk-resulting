package uk.gov.hmcts.cp.bulkresulting.web;

import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;
import uk.gov.hmcts.cp.bulkresulting.openapi.api.BatchesApi;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSubmission;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSubmitted;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchSubmissionService;

/** Submits a batch through the configured service. Only the UI stub is available today. */
@RestController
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

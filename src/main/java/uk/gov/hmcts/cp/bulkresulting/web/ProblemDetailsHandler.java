package uk.gov.hmcts.cp.bulkresulting.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.net.URI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.util.UrlPathHelper;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSubmission;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.TemplateCheck;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.TemplateProblem;
import uk.gov.hmcts.cp.bulkresulting.search.BusinessTypeNotAllowedException;
import uk.gov.hmcts.cp.bulkresulting.search.InvalidCallerException;
import uk.gov.hmcts.cp.bulkresulting.search.InvalidFilterException;
import uk.gov.hmcts.cp.bulkresulting.search.TooManyResultsException;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchDataCorruptedException;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchNotFoundException;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchStoreUnavailableException;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchSubmissionService;
import uk.gov.hmcts.cp.bulkresulting.submit.BulkIdReusedException;
import uk.gov.hmcts.cp.bulkresulting.submit.HearingCheckRefusedException;
import uk.gov.hmcts.cp.bulkresulting.submit.NoHearingsTakenException;
import uk.gov.hmcts.cp.bulkresulting.submit.Submission;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitRequestRefusedException;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitResult;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitterProfileException;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateRefusedException;

/**
 * Maps failures to RFC 9457 problem details. Each carries a machine-readable {@code code}.
 * Details never contain personal data.
 */
@RestControllerAdvice
public class ProblemDetailsHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(ProblemDetailsHandler.class);
    private static final String CODE = "code";
    private static final String HEARING_IDS = "hearingIds";
    private static final String INVALID_REQUEST = "INVALID_REQUEST";
    private static final String POST = "POST";
    private static final String BATCHES = "/batches";

    private final BatchSubmissionService submissions;
    private final UrlPathHelper urlPathHelper = new UrlPathHelper();

    /** Creates the handler with no submit to tell of request-step refusals. */
    public ProblemDetailsHandler() {
        this(new BatchSubmissionService() {
            @Override
            public SubmitResult.Accepted submit(final CallerContext caller, final Submission submission) {
                throw new UnsupportedOperationException("The problem handler never submits");
            }
        });
    }

    /**
     * Creates the handler.
     *
     * @param submissions the submit, told once of each {@code POST /batches} refused at the request step
     */
    @Autowired
    public ProblemDetailsHandler(final BatchSubmissionService submissions) {
        this.submissions = submissions;
    }

    /**
     * A filter the service refuses.
     *
     * @param exception the failure
     * @return 400
     */
    @ExceptionHandler(InvalidFilterException.class)
    public ProblemDetail invalidFilter(final InvalidFilterException exception) {
        return problem(HttpStatus.BAD_REQUEST, "INVALID_FILTER", exception.getMessage());
    }

    /**
     * A business type that is not a bulk business type.
     *
     * @param exception the failure
     * @return 400
     */
    @ExceptionHandler(BusinessTypeNotAllowedException.class)
    public ProblemDetail businessTypeNotAllowed(final BusinessTypeNotAllowedException exception) {
        return problem(HttpStatus.BAD_REQUEST, "BUSINESS_TYPE_NOT_ALLOWED", exception.getMessage());
    }

    /**
     * A parameter that is missing or of the wrong type: a malformed path variable (the {@code bulkId} of
     * {@code GET /batches/{bulkId}}) is {@code INVALID_REQUEST}, a query parameter {@code INVALID_FILTER}
     * (003 FR-026, FR-027). On {@code POST /batches} it is a body the contract refuses, and the submit is
     * told once, with the requested count unknown: no body was bound, so no hearing count is known
     * (dev team decision, 22 Dec 2026).
     *
     * @param exception the failure
     * @param request   the request
     * @return 400
     */
    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class,
        HandlerMethodValidationException.class, ConstraintViolationException.class})
    public ProblemDetail badParameter(final Exception exception, final HttpServletRequest request) {
        final ProblemDetail problem;
        if (POST.equals(request.getMethod())) {
            reportIfSubmit(request, null);
            problem = invalidRequest("The request body is not in the contract's schema");
        } else if (exception instanceof MethodArgumentTypeMismatchException mismatch
                && mismatch.getParameter().hasParameterAnnotation(PathVariable.class)) {
            problem = invalidRequest("A path variable is not in the contract's format");
        } else {
            problem = problem(HttpStatus.BAD_REQUEST, "INVALID_FILTER", "A query parameter is missing or invalid");
        }
        return problem;
    }

    /**
     * A request body that is missing, unreadable, carries an undeclared property or fails the
     * contract's constraints (003 FR-002). On {@code POST /batches} the submit is told once.
     *
     * @param exception the failure
     * @param request   the request
     * @return 400 {@code INVALID_REQUEST}
     */
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentNotValidException.class})
    public ProblemDetail unreadableBody(final Exception exception, final HttpServletRequest request) {
        reportIfSubmit(request, exception);
        return invalidRequest("The request body is missing, unreadable or not in the contract's schema");
    }

    /**
     * A submission refused before any Common Platform call.
     *
     * @param exception the failure
     * @return 400 with the refusal code
     */
    @ExceptionHandler(SubmitRequestRefusedException.class)
    public ProblemDetail submitRequestRefused(final SubmitRequestRefusedException exception) {
        return problem(HttpStatus.BAD_REQUEST, exception.getCode().name(), exception.getMessage());
    }

    /**
     * A hearing check that refused the submit.
     *
     * @param exception the failure
     * @return 400 naming the hearings
     */
    @ExceptionHandler(HearingCheckRefusedException.class)
    public ProblemDetail hearingCheckRefused(final HearingCheckRefusedException exception) {
        final ProblemDetail problem = problem(HttpStatus.BAD_REQUEST, exception.getCode(), exception.getMessage());
        problem.setProperty(HEARING_IDS, exception.getHearingIds());
        return problem;
    }

    /**
     * The template refused the submit (003 FR-013 to FR-017): the contract's
     * {@code TemplateRefusalProblem}, listing every problem in the order the checks give them, with the
     * values sent and expected, which appear only in this answer to the submitter.
     *
     * @param exception the failure
     * @return 400 {@code AECB_NOT_SUPPORTED} or {@code TEMPLATE_INVALID} with its {@code templateProblems}
     */
    @ExceptionHandler(TemplateRefusedException.class)
    public ProblemDetail templateRefused(final TemplateRefusedException exception) {
        final String detail = switch (exception.getCode()) {
            case AECB_NOT_SUPPORTED -> "The template has a next-hearing result, which bulk resulting does not apply";
            case TEMPLATE_INVALID -> "The template does not match reference data for the hearing date";
        };
        final ProblemDetail problem = problem(HttpStatus.BAD_REQUEST, exception.getCode().name(), detail);
        problem.setProperty("templateProblems", exception.getProblems().stream()
                .map(ProblemDetailsHandler::templateProblem).toList());
        return problem;
    }

    private static TemplateProblem templateProblem(
            final uk.gov.hmcts.cp.bulkresulting.template.TemplateProblem problem) {
        return new TemplateProblem(problem.lineIndex(), TemplateCheck.valueOf(problem.check().name()),
                problem.field(), problem.expected(), problem.sent(), problem.hearingDate());
    }

    /**
     * Every requested hearing is in flight elsewhere.
     *
     * @param exception the failure
     * @return 409 {@code NO_HEARINGS_TAKEN} naming the hearings
     */
    @ExceptionHandler(NoHearingsTakenException.class)
    public ProblemDetail noHearingsTaken(final NoHearingsTakenException exception) {
        final ProblemDetail problem = problem(HttpStatus.CONFLICT, "NO_HEARINGS_TAKEN", exception.getMessage());
        problem.setProperty(HEARING_IDS, exception.getHearingIds());
        return problem;
    }

    /**
     * A {@code bulkId} kept for another user or other content.
     *
     * @param exception the failure
     * @return 409 {@code BULK_ID_REUSED}
     */
    @ExceptionHandler(BulkIdReusedException.class)
    public ProblemDetail bulkIdReused(final BulkIdReusedException exception) {
        return problem(HttpStatus.CONFLICT, "BULK_ID_REUSED", exception.getMessage());
    }

    /**
     * The submitter's profile could not be read (003 FR-006): never 401 or 403.
     *
     * @param exception the failure
     * @return 503 {@code AUTHORISATION_UNAVAILABLE} when usersgroups gave no answer, otherwise 502
     */
    @ExceptionHandler(SubmitterProfileException.class)
    public ProblemDetail submitterProfile(final SubmitterProfileException exception) {
        LOGGER.error("Dependency usersgroups failed for the submitter's profile (upstream status {})",
                exception.getUpstreamStatus());
        final ProblemDetail problem = exception.isUnavailable()
                ? problem(HttpStatus.SERVICE_UNAVAILABLE, "AUTHORISATION_UNAVAILABLE", "usersgroups is unavailable")
                : problem(HttpStatus.BAD_GATEWAY, "DEPENDENCY_FAILED", "usersgroups returned an error");
        problem.setProperty("dependency", "usersgroups");
        return problem;
    }

    /**
     * The batch store failed.
     *
     * @param exception the failure
     * @return 503 {@code DEPENDENCY_UNAVAILABLE}
     */
    @ExceptionHandler(BatchStoreUnavailableException.class)
    public ProblemDetail batchStoreUnavailable(final BatchStoreUnavailableException exception) {
        LOGGER.error("The batch store failed: {}", exception.getMessage());
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE", "The batch store is unavailable");
    }

    /**
     * The stored batch holds data the contract does not define, so it is corrupted and cannot be read
     * (003 FR-028; dev team decision, 22 Dec 2026). The detail gives the reason and the batch's reference
     * ({@code COALESCE(batch_ref, bulk_id)}), so a withheld {@code bulkId} (FR-033a) is never shown; the
     * ERROR line names the same reference and the column, and no stored value.
     *
     * @param exception the failure
     * @return 503 {@code BATCH_DATA_CORRUPTED}
     */
    @ExceptionHandler(BatchDataCorruptedException.class)
    public ProblemDetail batchDataCorrupted(final BatchDataCorruptedException exception) {
        LOGGER.error("The stored batch {} is corrupted in {}: {}", exception.getReference(), exception.getColumn(),
                exception.getReason());
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "BATCH_DATA_CORRUPTED",
                "The stored batch is corrupted and cannot be read: " + exception.getReason()
                        + ". Contact support with batch reference " + exception.getReference());
    }

    /**
     * No batch has the {@code bulkId} read (003 FR-026).
     *
     * @param exception the failure
     * @return 404 {@code BATCH_NOT_FOUND}
     */
    @ExceptionHandler(BatchNotFoundException.class)
    public ProblemDetail batchNotFound(final BatchNotFoundException exception) {
        return problem(HttpStatus.NOT_FOUND, "BATCH_NOT_FOUND", exception.getMessage());
    }

    /**
     * A missing identity header.
     *
     * @param exception the failure
     * @return 401 for CJSCPPUID, otherwise 400
     */
    @ExceptionHandler(MissingRequestHeaderException.class)
    public ProblemDetail missingHeader(final MissingRequestHeaderException exception) {
        return "CJSCPPUID".equalsIgnoreCase(exception.getHeaderName())
                ? problem(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "The CJSCPPUID header is required")
                : problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "A required header is missing");
    }

    /**
     * An identity header that is not a user id.
     *
     * @param exception the failure
     * @return 401
     */
    @ExceptionHandler(InvalidCallerException.class)
    public ProblemDetail invalidCaller(final InvalidCallerException exception) {
        return problem(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", exception.getMessage());
    }

    /**
     * A search too broad to show completely.
     *
     * @param exception the failure
     * @return 422
     */
    @ExceptionHandler(TooManyResultsException.class)
    public ProblemDetail tooManyResults(final TooManyResultsException exception) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "TOO_MANY_RESULTS", exception.getMessage());
    }

    /**
     * A Common Platform dependency that failed.
     *
     * @param exception the failure
     * @return 403 when it refused the user, 503 when it gave no answer, otherwise 502
     */
    @ExceptionHandler(CpDependencyException.class)
    public ProblemDetail dependency(final CpDependencyException exception) {
        LOGGER.error("Dependency {} failed ({}, upstream status {}): {}", exception.getDependency(),
                exception.getKind(), exception.getUpstreamStatus(), exception.getMessage());
        final ProblemDetail problem = switch (exception.getKind()) {
            case ACCESS_DENIED -> problem(HttpStatus.FORBIDDEN, "DEPENDENCY_ACCESS_DENIED",
                    exception.getDependency() + " refused the request for this user");
            case UNAVAILABLE -> problem(HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE",
                    exception.getDependency() + " is unavailable");
            case BAD_RESPONSE -> problem(HttpStatus.BAD_GATEWAY, "DEPENDENCY_FAILED",
                    exception.getDependency() + " returned an error");
        };
        problem.setProperty("dependency", exception.getDependency());
        return problem;
    }

    /**
     * Tells the submit of a {@code POST /batches} refused at the request step, before it reached the
     * controller (003 plan, Logging): once, with the hearing ids the bound body named, 0 when the body
     * could not be read, or unknown (null) when the refusal came before any body was bound. The path is
     * read as {@code ActionHeaderFilter} reads it ({@link UrlPathHelper#getPathWithinApplication}: without
     * the context path, path parameters removed, percent-encoding decoded and repeated slashes merged), so
     * a request that filter names as the submit is reported. Any other route is not a submit and is not
     * reported.
     *
     * @param exception the body-level failure, or null when no body was bound
     */
    private void reportIfSubmit(final HttpServletRequest request, final Exception exception) {
        final String path = urlPathHelper.getPathWithinApplication(request);
        if (POST.equals(request.getMethod()) && BATCHES.equals(path)) {
            submissions.requestRefused(exception == null ? null : requested(exception));
        }
    }

    private static int requested(final Exception exception) {
        int requested = 0;
        if (exception instanceof MethodArgumentNotValidException invalid
                && invalid.getTarget() instanceof BatchSubmission body) {
            requested = BatchesController.requested(body.getHearingIds());
        }
        return requested;
    }

    private static ProblemDetail invalidRequest(final String detail) {
        return problem(HttpStatus.BAD_REQUEST, INVALID_REQUEST, detail);
    }

    private static ProblemDetail problem(final HttpStatus status, final String code, final String detail) {
        final ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create("about:blank"));
        problem.setProperty(CODE, code);
        return problem;
    }
}

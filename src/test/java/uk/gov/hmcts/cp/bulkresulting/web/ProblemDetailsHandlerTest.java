package uk.gov.hmcts.cp.bulkresulting.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.list;
import static org.mockito.Mockito.mock;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.ProblemDetail;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import uk.gov.hmcts.cp.bulkresulting.openapi.api.BatchesApi;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.TemplateProblem;
import uk.gov.hmcts.cp.bulkresulting.search.InvalidCallerException;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchNotFoundException;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchStoreUnavailableException;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateCheck;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateRefusedException;

class ProblemDetailsHandlerTest {

    private final ProblemDetailsHandler handler = new ProblemDetailsHandler();

    @Test
    void dependency_access_denied_should_be_403_with_the_dependency_named() {
        final ProblemDetail problem = handler.dependency(new CpDependencyException("listing",
                CpDependencyException.Kind.ACCESS_DENIED, 403, "refused"));

        assertThat(problem.getStatus()).isEqualTo(403);
        assertThat(problem.getProperties()).containsEntry("code", "DEPENDENCY_ACCESS_DENIED")
                .containsEntry("dependency", "listing");
    }

    @Test
    void missing_headers_should_be_401_for_the_user_and_400_otherwise() {
        final MethodParameter parameter = mock(MethodParameter.class);

        assertThat(handler.missingHeader(new MissingRequestHeaderException("CJSCPPUID", parameter)).getStatus())
                .isEqualTo(401);
        assertThat(handler.missingHeader(new MissingRequestHeaderException("X-OTHER", parameter)).getStatus())
                .isEqualTo(400);
    }

    @Test
    void invalid_caller_should_be_401() {
        assertThat(handler.invalidCaller(new InvalidCallerException("bad")).getStatus()).isEqualTo(401);
    }

    @Test
    void an_unknown_batch_should_be_404_batch_not_found() {
        final ProblemDetail problem = handler.batchNotFound(new BatchNotFoundException());

        assertThat(problem.getStatus()).isEqualTo(404);
        assertThat(problem.getProperties()).containsEntry("code", "BATCH_NOT_FOUND");
    }

    @Test
    void a_malformed_path_variable_should_be_an_invalid_request_and_a_malformed_query_parameter_an_invalid_filter()
            throws Exception {
        final MethodParameter bulkId = new MethodParameter(BatchesApi.class.getMethod("getBatch", String.class,
                UUID.class, String.class), 1);
        final MethodParameter court = new MethodParameter(BatchesApi.class.getMethod("listBatches", String.class,
                UUID.class, String.class, Integer.class), 1);
        final MockHttpServletRequest get = new MockHttpServletRequest("GET", "/batches/not-a-uuid");

        final ProblemDetail path = handler.badParameter(new MethodArgumentTypeMismatchException("not-a-uuid",
                UUID.class, "bulkId", bulkId, new IllegalArgumentException("bad")), get);
        final ProblemDetail query = handler.badParameter(new MethodArgumentTypeMismatchException("not-a-uuid",
                UUID.class, "court", court, new IllegalArgumentException("bad")), get);

        assertThat(path.getStatus()).isEqualTo(400);
        assertThat(path.getProperties()).containsEntry("code", "INVALID_REQUEST");
        assertThat(query.getStatus()).isEqualTo(400);
        assertThat(query.getProperties()).containsEntry("code", "INVALID_FILTER");
    }

    @Test
    void a_batch_store_failure_should_be_503_dependency_unavailable_without_the_exception_text() {
        final ProblemDetail problem = handler.batchStoreUnavailable(new BatchStoreUnavailableException(
                "internal detail not for callers", new IllegalStateException("connection refused")));

        assertThat(problem.getStatus()).isEqualTo(503);
        assertThat(problem.getProperties()).containsEntry("code", "DEPENDENCY_UNAVAILABLE");
        assertThat(problem.getDetail() + problem.getTitle() + problem.getProperties())
                .doesNotContain("internal detail").doesNotContain("connection refused");
    }

    @Test
    void a_template_refusal_should_be_400_with_its_code_and_every_problem_in_the_contracts_shape() {
        final LocalDate day = LocalDate.of(2026, 12, 1);
        final ProblemDetail problem = handler.templateRefused(new TemplateRefusedException(
                TemplateRefusedException.Code.TEMPLATE_INVALID, List.of(
                        new uk.gov.hmcts.cp.bulkresulting.template.TemplateProblem(0, TemplateCheck.NOT_BULK_RESULT,
                                "resultDefinitionId", null, "d0000000-0000-4000-8000-000000000001", day),
                        new uk.gov.hmcts.cp.bulkresulting.template.TemplateProblem(2, TemplateCheck.TEMPLATE_LINK,
                                "childLineIds[0]", null, "d0000000-0000-4000-8000-000000000002", day),
                        new uk.gov.hmcts.cp.bulkresulting.template.TemplateProblem(2, TemplateCheck.LINE_FIELD,
                                "resultLabel", "Expected label", "Sent label", day))));

        assertThat(problem.getStatus()).isEqualTo(400);
        assertThat(problem.getType()).hasToString("about:blank");
        assertThat(problem.getProperties()).containsEntry("code", "TEMPLATE_INVALID");
        assertThat(problem.getProperties().get("templateProblems")).asInstanceOf(list(TemplateProblem.class)).containsExactly(
                new TemplateProblem(0, uk.gov.hmcts.cp.bulkresulting.openapi.model.TemplateCheck.NOT_BULK_RESULT,
                        "resultDefinitionId", null, "d0000000-0000-4000-8000-000000000001", day),
                new TemplateProblem(2, uk.gov.hmcts.cp.bulkresulting.openapi.model.TemplateCheck.TEMPLATE_LINK,
                        "childLineIds[0]", null, "d0000000-0000-4000-8000-000000000002", day),
                new TemplateProblem(2, uk.gov.hmcts.cp.bulkresulting.openapi.model.TemplateCheck.LINE_FIELD,
                        "resultLabel", "Expected label", "Sent label", day));
    }

    @Test
    void an_aecb_refusal_should_be_400_aecb_not_supported_naming_the_lines_without_values_in_its_detail() {
        final ProblemDetail problem = handler.templateRefused(new TemplateRefusedException(
                TemplateRefusedException.Code.AECB_NOT_SUPPORTED, List.of(
                        new uk.gov.hmcts.cp.bulkresulting.template.TemplateProblem(1,
                                TemplateCheck.NEXT_HEARING_RESULT, "shortCode", "AECB", "AECB",
                                LocalDate.of(2026, 12, 1)))));

        assertThat(problem.getStatus()).isEqualTo(400);
        assertThat(problem.getProperties()).containsEntry("code", "AECB_NOT_SUPPORTED");
        assertThat(problem.getProperties().get("templateProblems")).asInstanceOf(list(TemplateProblem.class)).hasSize(1);
        assertThat(problem.getDetail()).doesNotContain("AECB");
    }
}

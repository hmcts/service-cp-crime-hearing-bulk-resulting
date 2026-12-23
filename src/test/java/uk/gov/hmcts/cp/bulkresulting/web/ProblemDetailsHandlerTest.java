package uk.gov.hmcts.cp.bulkresulting.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.list;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import jakarta.validation.ConstraintViolationException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.openapi.api.BatchesApi;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BatchSubmission;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.BulkIdReusedProblem;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.CodedProblem;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.HearingCheckProblem;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.NoHearingsTakenProblem;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.SubmitRequestProblem;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.TemplateProblem;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.TemplateRefusalProblem;
import uk.gov.hmcts.cp.bulkresulting.search.InvalidCallerException;
import uk.gov.hmcts.cp.bulkresulting.search.TooManyResultsException;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchDataCorruptedException;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchNotFoundException;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchStoreUnavailableException;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchSubmissionService;
import uk.gov.hmcts.cp.bulkresulting.submit.BulkIdReusedException;
import uk.gov.hmcts.cp.bulkresulting.submit.HearingCheckRefusedException;
import uk.gov.hmcts.cp.bulkresulting.submit.NoHearingsTakenException;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitRequestRefusedException;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitterProfileException;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateCheck;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateRefusedException;

class ProblemDetailsHandlerTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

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
    @DisplayName("A corrupted stored batch is 503 BATCH_DATA_CORRUPTED naming its reason and reference, logged at ERROR")
    void a_corrupted_stored_batch_should_be_503_batch_data_corrupted_naming_the_reason_and_the_reference() {
        final String reference = "f0000000-0000-4000-8000-000000000009";
        final BatchDataCorruptedException corrupted = new BatchDataCorruptedException(reference,
                "bulk_resulting.template", "bulk_resulting.template line at index 1 has no shortCode");
        final ProblemDetail[] answer = new ProblemDetail[1];

        final List<String> lines = CapturedLogs.during(() -> answer[0] = handler.batchDataCorrupted(corrupted));

        final CodedProblem problem = asVariant(answer[0], CodedProblem.class, 503);
        assertThat(problem.getCode()).isEqualTo("BATCH_DATA_CORRUPTED");
        assertThat(problem.getDetail()).isEqualTo("The stored batch is corrupted and cannot be read: bulk_resulting.template"
                + " line at index 1 has no shortCode. Contact support with batch reference " + reference);
        assertThat(lines).anySatisfy(line -> assertThat(line).contains(reference).contains("bulk_resulting.template"));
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

    /** The body as it is written: the standard members with the properties alongside them. */
    private static Map<String, Object> body(final ProblemDetail problem) {
        final Map<String, Object> body = new HashMap<>();
        body.put("type", problem.getType().toString());
        body.put("title", problem.getTitle());
        body.put("status", problem.getStatus());
        body.put("detail", problem.getDetail());
        body.putAll(problem.getProperties());
        return body;
    }

    /** Reads the body as its 0.4.0 variant, so a code outside the variant's enum fails, and checks it. */
    private static <T> T asVariant(final ProblemDetail problem, final Class<T> variant, final int status) {
        assertThat(problem.getStatus()).isEqualTo(status);
        assertThat(problem.getType()).hasToString("about:blank");
        assertThat(problem.getProperties().get("code")).isNotNull();
        return MAPPER.convertValue(body(problem), variant);
    }

    @Nested
    @DisplayName("Every refusal 003 adds, read as its 0.4.0 variant (SC-006)")
    class Variants {

        private static final UUID HEARING = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");

        @Test
        @DisplayName("The 0.4.0 SubmitRequestProblem has no HEARING_DATE_OUT_OF_RANGE, and every code it has is produced")
        void the_submit_request_problem_should_carry_exactly_the_request_refusals_and_no_hearing_date_range() {
            assertThat(Arrays.stream(SubmitRequestProblem.CodeEnum.values()).map(SubmitRequestProblem.CodeEnum::getValue))
                    .containsExactlyInAnyOrderElementsOf(Arrays.stream(SubmitRequestRefusedException.Code.values())
                            .map(Enum::name).toList())
                    .doesNotContain("HEARING_DATE_OUT_OF_RANGE");
        }

        @ParameterizedTest
        @EnumSource(SubmitRequestRefusedException.Code.class)
        void a_request_refusal_should_be_a_submit_request_problem(final SubmitRequestRefusedException.Code code) {
            final SubmitRequestProblem problem = asVariant(handler.submitRequestRefused(
                    new SubmitRequestRefusedException(code, "refused")), SubmitRequestProblem.class, 400);

            assertThat(problem.getCode().getValue()).isEqualTo(code.name());
        }

        @ParameterizedTest
        @ValueSource(strings = {"HEARING_NOT_FOUND", "HEARING_NOT_AT_COURT", "HEARING_NOT_ON_DATE",
            "HEARING_NOT_BULK_BUSINESS_TYPE"})
        void a_hearing_check_refusal_should_be_a_hearing_check_problem_naming_the_hearings(final String code) {
            final HearingCheckProblem problem = asVariant(handler.hearingCheckRefused(
                    new HearingCheckRefusedException(code, List.of(HEARING))), HearingCheckProblem.class, 400);

            assertThat(problem.getCode().getValue()).isEqualTo(code);
            assertThat(problem.getHearingIds()).containsExactly(HEARING);
        }

        @ParameterizedTest
        @EnumSource(TemplateRefusedException.Code.class)
        void a_template_refusal_should_be_a_template_refusal_problem_with_its_problems(
                final TemplateRefusedException.Code code) {
            final TemplateRefusalProblem problem = asVariant(handler.templateRefused(new TemplateRefusedException(code,
                    List.of(new uk.gov.hmcts.cp.bulkresulting.template.TemplateProblem(0, TemplateCheck.NOT_BULK_RESULT,
                            "resultDefinitionId", null, null, LocalDate.of(2026, 12, 1))))),
                    TemplateRefusalProblem.class, 400);

            assertThat(problem.getCode().getValue()).isEqualTo(code.name());
            assertThat(problem.getTemplateProblems()).hasSize(1);
        }

        @Test
        void no_hearing_taken_should_be_a_no_hearings_taken_problem_naming_every_hearing() {
            final NoHearingsTakenProblem problem = asVariant(handler.noHearingsTaken(
                    new NoHearingsTakenException(List.of(HEARING))), NoHearingsTakenProblem.class, 409);

            assertThat(problem.getCode().getValue()).isEqualTo("NO_HEARINGS_TAKEN");
            assertThat(problem.getHearingIds()).containsExactly(HEARING);
        }

        @Test
        void a_reused_bulk_id_should_be_a_bulk_id_reused_problem() {
            final BulkIdReusedProblem problem = asVariant(handler.bulkIdReused(new BulkIdReusedException()),
                    BulkIdReusedProblem.class, 409);

            assertThat(problem.getCode().getValue()).isEqualTo("BULK_ID_REUSED");
        }

        @ParameterizedTest
        @CsvSource({"ACCESS_DENIED, 403, DEPENDENCY_ACCESS_DENIED", "UNAVAILABLE, 503, DEPENDENCY_UNAVAILABLE",
            "BAD_RESPONSE, 502, DEPENDENCY_FAILED"})
        void a_dependency_failure_should_be_a_coded_problem(final CpDependencyException.Kind kind, final int status,
                                                            final String code) {
            final CodedProblem problem = asVariant(handler.dependency(new CpDependencyException("referencedata", kind,
                    500, "failed")), CodedProblem.class, status);

            assertThat(problem.getCode()).isEqualTo(code);
        }

        @ParameterizedTest
        @CsvSource({"true, 503, AUTHORISATION_UNAVAILABLE", "false, 502, DEPENDENCY_FAILED"})
        void a_profile_failure_should_be_a_coded_problem(final boolean unavailable, final int status,
                                                         final String code) {
            final CodedProblem problem = asVariant(handler.submitterProfile(new SubmitterProfileException(unavailable,
                    unavailable ? 0 : 500, "failed")), CodedProblem.class, status);

            assertThat(problem.getCode()).isEqualTo(code);
        }

        @Test
        void the_other_refusals_should_be_coded_problems() {
            assertThat(asVariant(handler.tooManyResults(new TooManyResultsException("too many")), CodedProblem.class,
                    422).getCode()).isEqualTo("TOO_MANY_RESULTS");
            assertThat(asVariant(handler.batchStoreUnavailable(new BatchStoreUnavailableException("down", null)),
                    CodedProblem.class, 503).getCode()).isEqualTo("DEPENDENCY_UNAVAILABLE");
            assertThat(asVariant(handler.batchNotFound(new BatchNotFoundException()), CodedProblem.class, 404)
                    .getCode()).isEqualTo("BATCH_NOT_FOUND");
            assertThat(asVariant(handler.invalidCaller(new InvalidCallerException("bad")), CodedProblem.class, 401)
                    .getCode()).isEqualTo("UNAUTHENTICATED");
        }
    }

    @Nested
    @DisplayName("A request-step refusal of POST /batches reaches the submit observer once (003 plan, Logging)")
    class RequestStepRefusals {

        private final BatchSubmissionService submissions = mock(BatchSubmissionService.class);
        private final ProblemDetailsHandler reporting = new ProblemDetailsHandler(submissions);

        private MockHttpServletRequest submit() {
            final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/bulkresulting/batches");
            request.setContextPath("/bulkresulting");
            return request;
        }

        @Test
        void an_unreadable_submit_body_should_be_reported_with_no_hearing_requested() {
            final ProblemDetail problem = reporting.unreadableBody(
                    new HttpMessageNotReadableException("bad", mock(HttpInputMessage.class)), submit());

            assertThat(problem.getStatus()).isEqualTo(400);
            assertThat(problem.getProperties()).containsEntry("code", "INVALID_REQUEST");
            verify(submissions).requestRefused(0);
        }

        @Test
        void a_submit_body_failing_bean_validation_should_be_reported_with_its_hearing_count() throws Exception {
            final BatchSubmission body = new BatchSubmission().hearingIds(List.of(UUID.randomUUID(),
                    UUID.randomUUID(), UUID.randomUUID()));
            final MethodParameter parameter = new MethodParameter(BatchesApi.class.getMethod("submitBatch",
                    String.class, BatchSubmission.class, String.class), 1);

            reporting.unreadableBody(new MethodArgumentNotValidException(parameter,
                    new BeanPropertyBindingResult(body, "batchSubmission")), submit());

            verify(submissions).requestRefused(3);
        }

        @Test
        void a_bad_parameter_of_a_submit_should_be_reported_once() {
            final ProblemDetail problem = reporting.badParameter(
                    new ConstraintViolationException("bad", Set.of()), submit());

            assertThat(problem.getProperties()).containsEntry("code", "INVALID_REQUEST");
            verify(submissions).requestRefused(null);
        }

        @ParameterizedTest
        @ValueSource(strings = {"/bulkresulting/batches;v=1", "/bulkresulting/%62atches", "/bulkresulting//batches"})
        void a_submit_whose_path_matches_only_once_normalised_should_be_reported_once(final String uri) {
            final MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
            request.setContextPath("/bulkresulting");

            reporting.unreadableBody(new HttpMessageNotReadableException("bad", mock(HttpInputMessage.class)), request);

            verify(submissions).requestRefused(0);
        }

        @Test
        void a_refusal_of_another_route_should_not_be_reported() throws Exception {
            final MethodParameter bulkId = new MethodParameter(BatchesApi.class.getMethod("getBatch", String.class,
                    UUID.class, String.class), 1);

            reporting.badParameter(new MethodArgumentTypeMismatchException("not-a-uuid", UUID.class, "bulkId",
                    bulkId, new IllegalArgumentException("bad")), new MockHttpServletRequest("GET", "/batches/x"));
            reporting.unreadableBody(new HttpMessageNotReadableException("bad", mock(HttpInputMessage.class)),
                    new MockHttpServletRequest("POST", "/hearings"));
            reporting.badParameter(new ConstraintViolationException("bad", Set.of()),
                    new MockHttpServletRequest("GET", "/batches"));

            verify(submissions, never()).requestRefused(any());
        }
    }
}

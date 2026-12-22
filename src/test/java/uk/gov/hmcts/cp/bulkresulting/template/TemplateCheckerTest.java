package uk.gov.hmcts.cp.bulkresulting.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.BULK_GROUP;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.HEARING_DATE;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.bulk;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.choice;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.definition;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.id;
import static uk.gov.hmcts.cp.bulkresulting.template.TemplateFixtures.notepad;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import uk.gov.hmcts.cp.bulkresulting.search.BoundedParallel;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitCalls;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;
import uk.gov.hmcts.cp.bulkresulting.template.NotepadDefinition.ChildDefinition;
import uk.gov.hmcts.cp.bulkresulting.template.NotepadDefinition.PromptChoice;
import uk.gov.hmcts.cp.bulkresulting.template.NotepadDefinition.RuleType;
import uk.gov.hmcts.cp.bulkresulting.template.port.NotepadDefinitions;
import uk.gov.hmcts.cp.bulkresulting.template.port.ResultDefinitions;
import uk.gov.hmcts.cp.bulkresulting.template.port.TemplateCheckRecorder;

@DisplayName("The template step of the submit (003 FR-012 to FR-019)")
class TemplateCheckerTest {

    private static final CallerContext CALLER = new CallerContext("66666666-6666-4666-8666-666666666666",
            Optional.empty());
    private static final UUID REFERENCE = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000001");
    private static final UUID WDN = id(1);
    private static final UUID FINE = id(2);
    private static final UUID OTHER = id(3);
    private static final UUID AECB = id(4);
    private static final UUID NEXH = id(5);
    private static final UUID PARENT = id(6);
    private static final UUID CHILD = id(7);
    private static final UUID UNKNOWN = id(8);
    private static final UUID INT_PROMPT = id(101);
    private static final UUID REQUIRED_PROMPT = id(102);
    private static final String WDN_CODE = "WDN";

    private final ResultDefinitions resultDefinitions = mock(ResultDefinitions.class);
    private final NotepadDefinitions notepads = mock(NotepadDefinitions.class);
    private final TemplateCheckRecorder recorder = mock(TemplateCheckRecorder.class);
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final TemplateChecker checker = new TemplateChecker(resultDefinitions, notepads, recorder,
            new BoundedParallel(executor, 2));
    private final Map<UUID, ResultDefinitionFacts> definitions = new HashMap<>();

    @BeforeEach
    void referenceData() {
        definitions.put(WDN, bulk(WDN, WDN_CODE));
        definitions.put(FINE, definition(FINE, "FINE", "Y", List.of(BULK_GROUP)));
        definitions.put(OTHER, definition(OTHER, "OTHER", "N", List.of("Enforcement")));
        definitions.put(AECB, definition(AECB, "AECB", "N", List.of(BULK_GROUP)));
        definitions.put(NEXH, definition(NEXH, "NEXH", "N", List.of("Listing")));
        definitions.put(PARENT, bulk(PARENT, "PARENT"));
        definitions.put(CHILD, bulk(CHILD, "CHILD"));
        when(resultDefinitions.validOn(eq(HEARING_DATE), anySet(), eq(CALLER))).thenAnswer(invocation -> {
            final Set<UUID> asked = invocation.getArgument(1);
            final Map<UUID, ResultDefinitionFacts> answer = new HashMap<>();
            asked.stream().filter(definitions::containsKey).forEach(asking -> answer.put(asking, definitions.get(asking)));
            return Map.copyOf(answer);
        });
        when(notepads.definition(eq(WDN_CODE), eq(HEARING_DATE), eq(CALLER))).thenReturn(notepad(WDN,
                List.of(choice(INT_PROMPT, "INT")), List.of()));
        when(notepads.definition(eq("FINE"), eq(HEARING_DATE), eq(CALLER))).thenReturn(notepad(FINE, List.of(),
                List.of()));
        when(notepads.definition(eq("OTHER"), eq(HEARING_DATE), eq(CALLER))).thenReturn(notepad(OTHER, List.of(),
                List.of()));
        when(notepads.definition(eq("CHILD"), eq(HEARING_DATE), eq(CALLER))).thenReturn(notepad(CHILD,
                List.of(choice(REQUIRED_PROMPT, "TXT", true, false, List.of(), List.of())), List.of()));
        when(notepads.definition(eq("PARENT"), eq(HEARING_DATE), eq(CALLER))).thenReturn(notepad(PARENT, List.of(),
                List.of(new ChildDefinition(CHILD.toString(), "CHILD", RuleType.OPTIONAL, false))));
    }

    @AfterEach
    void stopExecutor() {
        executor.close();
    }

    /** A line as reference data defines it: its definition's short code and label, offence level, category F. */
    private static TemplateLine line(final UUID definitionId, final String shortCode, final List<TemplatePrompt> prompts) {
        return new TemplateLine(UUID.randomUUID(), List.of(), definitionId, shortCode, "Label " + shortCode,
                ResultLevel.OFFENCE, "F", null, null, prompts);
    }

    private static TemplateLine line(final UUID definitionId, final String shortCode) {
        return line(definitionId, shortCode, List.of());
    }

    private static TemplateLine relabelled(final TemplateLine line, final String label) {
        return new TemplateLine(line.lineId(), line.childLineIds(), line.resultDefinitionId(), line.shortCode(), label,
                line.level(), line.category(), line.nonStandaloneAncillaryResult(), line.autoPopulateBooleanResult(),
                line.prompts());
    }

    private static TemplateLine withId(final TemplateLine line, final UUID lineId, final List<UUID> children) {
        return new TemplateLine(lineId, children, line.resultDefinitionId(), line.shortCode(), line.resultLabel(),
                line.level(), line.category(), line.nonStandaloneAncillaryResult(), line.autoPopulateBooleanResult(),
                line.prompts());
    }

    private static TemplatePrompt intPrompt(final String value) {
        final PromptChoice choice = choice(INT_PROMPT, "INT");
        return new TemplatePrompt(INT_PROMPT, choice.promptRef(), choice.label(), value, null);
    }

    private void check(final List<TemplateLine> template, final TemplateValidationMode mode) {
        checker.check(template, HEARING_DATE, mode, REFERENCE, CALLER);
    }

    private TemplateRefusedException refusal(final List<TemplateLine> template, final TemplateValidationMode mode) {
        final List<TemplateRefusedException> refused = new ArrayList<>();
        assertThatThrownBy(() -> check(template, mode)).isInstanceOfSatisfying(TemplateRefusedException.class,
                refused::add);
        return refused.getFirst();
    }

    @Nested
    @DisplayName("Read 1, the result definitions on the hearing date, in every mode")
    class ResultDefinitionsRead {

        @ParameterizedTest
        @EnumSource(TemplateValidationMode.class)
        void check_should_read_the_distinct_result_definitions_on_the_hearing_date_as_the_submitter(
                final TemplateValidationMode mode) {
            check(List.of(line(WDN, WDN_CODE), line(WDN, WDN_CODE), line(PARENT, "PARENT")), mode);

            verify(resultDefinitions).validOn(HEARING_DATE, Set.of(WDN, PARENT), CALLER);
        }

        @Test
        void check_should_not_ask_for_a_line_that_names_no_result_definition() {
            final TemplateLine named = line(WDN, WDN_CODE);
            final TemplateLine unnamed = line(null, "NONE");

            final TemplateRefusedException refused = refusal(List.of(named, unnamed), TemplateValidationMode.ENFORCE);

            verify(resultDefinitions).validOn(HEARING_DATE, Set.of(WDN), CALLER);
            assertThat(refused.getProblems()).extracting(TemplateProblem::lineIndex, TemplateProblem::check)
                    .containsExactly(tuple(1, TemplateCheck.NOT_BULK_RESULT));
        }

        @ParameterizedTest
        @EnumSource(TemplateValidationMode.class)
        void check_when_read_1_fails_should_pass_the_failure_on_even_with_a_line_failing_a_guard(
                final TemplateValidationMode mode) {
            final CpDependencyException unavailable = new CpDependencyException("referencedata",
                    CpDependencyException.Kind.UNAVAILABLE, 503, "no answer");
            when(resultDefinitions.validOn(any(), anySet(), any())).thenThrow(unavailable);

            assertThatThrownBy(() -> check(List.of(line(FINE, "FINE")), mode)).isSameAs(unavailable);
            verifyNoInteractions(notepads, recorder);
        }
    }

    @Nested
    @DisplayName("AECB and next-hearing lines, decided first and alone (FR-014)")
    class NextHearing {

        @ParameterizedTest
        @EnumSource(TemplateValidationMode.class)
        void check_of_the_ordinary_aecb_template_should_name_only_its_next_hearing_lines_with_no_notepad_read(
                final TemplateValidationMode mode) {
            final TemplateLine nextHearing = line(NEXH, "NEXH");
            final TemplateLine aecb = withId(line(AECB, "AECB"), UUID.randomUUID(), List.of(nextHearing.lineId()));

            final TemplateRefusedException refused = refusal(List.of(aecb, nextHearing, line(WDN, WDN_CODE)), mode);

            assertThat(refused.getCode()).isEqualTo(TemplateRefusedException.Code.AECB_NOT_SUPPORTED);
            assertThat(refused.getProblems()).extracting(TemplateProblem::lineIndex, TemplateProblem::check)
                    .containsExactly(tuple(0, TemplateCheck.NEXT_HEARING_RESULT), tuple(1, TemplateCheck.NEXT_HEARING_RESULT));
            verifyNoInteractions(notepads, recorder);
        }

        @ParameterizedTest
        @EnumSource(TemplateValidationMode.class)
        void check_of_an_aecb_template_with_a_financial_line_should_still_be_aecb_not_supported(
                final TemplateValidationMode mode) {
            final TemplateRefusedException refused = refusal(List.of(line(FINE, "FINE"), line(AECB, "aecb")), mode);

            assertThat(refused.getCode()).isEqualTo(TemplateRefusedException.Code.AECB_NOT_SUPPORTED);
            assertThat(refused.getProblems()).extracting(TemplateProblem::lineIndex, TemplateProblem::check)
                    .containsExactly(tuple(1, TemplateCheck.NEXT_HEARING_RESULT));
        }

        @ParameterizedTest
        @EnumSource(TemplateValidationMode.class)
        void check_of_a_sent_aecb_short_code_with_read_1_answering_should_list_every_next_hearing_line_with_its_values(
                final TemplateValidationMode mode) {
            final TemplateRefusedException refused = refusal(List.of(line(WDN, WDN_CODE), line(AECB, "AECB"),
                    line(NEXH, WDN_CODE)), mode);

            assertThat(refused.getCode()).isEqualTo(TemplateRefusedException.Code.AECB_NOT_SUPPORTED);
            assertThat(refused.getProblems()).containsExactly(
                    new TemplateProblem(1, TemplateCheck.NEXT_HEARING_RESULT, "shortCode", "AECB", "AECB", HEARING_DATE),
                    new TemplateProblem(2, TemplateCheck.NEXT_HEARING_RESULT, "shortCode", "NEXH", WDN_CODE,
                            HEARING_DATE));
            verify(resultDefinitions).validOn(HEARING_DATE, Set.of(WDN, AECB, NEXH), CALLER);
            verifyNoInteractions(notepads, recorder);
        }

        @ParameterizedTest
        @EnumSource(TemplateValidationMode.class)
        void check_of_a_sent_next_hearing_short_code_should_be_aecb_not_supported_when_the_definitions_read_fails(
                final TemplateValidationMode mode) {
            when(resultDefinitions.validOn(eq(HEARING_DATE), anySet(), eq(CALLER))).thenThrow(new CpDependencyException(
                    "referencedata", CpDependencyException.Kind.UNAVAILABLE, 503, "no answer"));

            final TemplateRefusedException refused = refusal(List.of(line(WDN, WDN_CODE), line(NEXH, "nexh")), mode);

            assertThat(refused.getCode()).isEqualTo(TemplateRefusedException.Code.AECB_NOT_SUPPORTED);
            assertThat(refused.getProblems()).singleElement().isEqualTo(new TemplateProblem(1,
                    TemplateCheck.NEXT_HEARING_RESULT, "shortCode", null, "nexh", HEARING_DATE));
            verify(resultDefinitions).validOn(HEARING_DATE, Set.of(WDN, NEXH), CALLER);
            verifyNoInteractions(notepads, recorder);
        }

        @Test
        void check_of_a_line_whose_definition_is_a_next_hearing_result_should_name_it_whatever_short_code_was_sent() {
            final TemplateRefusedException refused = refusal(List.of(line(NEXH, WDN_CODE)),
                    TemplateValidationMode.OFF);

            assertThat(refused.getCode()).isEqualTo(TemplateRefusedException.Code.AECB_NOT_SUPPORTED);
            assertThat(refused.getProblems()).singleElement()
                    .isEqualTo(new TemplateProblem(0, TemplateCheck.NEXT_HEARING_RESULT, "shortCode", "NEXH", WDN_CODE,
                            HEARING_DATE));
        }
    }

    @Nested
    @DisplayName("Read 2, the notepad definitions, only in enforce and log-only")
    class NotepadRead {

        @ParameterizedTest
        @EnumSource(value = TemplateValidationMode.class, names = {"ENFORCE", "LOG_ONLY"})
        void check_should_read_each_distinct_short_code_once_as_its_definition_names_it(
                final TemplateValidationMode mode) {
            // The lower-case short code sent is itself a difference; only the reads are judged here.
            catchThrowable(() -> check(List.of(line(WDN, "wdn"), line(WDN, WDN_CODE), line(PARENT, "PARENT")), mode));

            verify(notepads, times(1)).definition(WDN_CODE, HEARING_DATE, CALLER);
            verify(notepads, times(1)).definition("PARENT", HEARING_DATE, CALLER);
        }

        @Test
        void check_should_read_no_notepad_for_a_line_with_no_definition_on_the_date() {
            refusal(List.of(line(UNKNOWN, "GONE"), line(WDN, WDN_CODE)), TemplateValidationMode.ENFORCE);

            verify(notepads).definition(WDN_CODE, HEARING_DATE, CALLER);
            verify(notepads, times(1)).definition(any(), any(), any());
        }

        @Test
        void check_in_off_should_read_no_notepad_and_judge_no_consistency() {
            final TemplateLine broken = relabelled(line(WDN, WDN_CODE, List.of(intPrompt("not a number"))), "Wrong");

            assertThatCode(() -> check(List.of(broken, withId(line(WDN, WDN_CODE), broken.lineId(), List.of())),
                    TemplateValidationMode.OFF)).doesNotThrowAnyException();
            verifyNoInteractions(notepads, recorder);
        }

        @ParameterizedTest
        @EnumSource(value = TemplateValidationMode.class, names = {"ENFORCE", "LOG_ONLY"})
        void check_when_a_notepad_read_fails_should_pass_the_failure_on_even_with_a_line_failing_a_guard(
                final TemplateValidationMode mode) {
            final CpDependencyException unavailable = new CpDependencyException("referencedata",
                    CpDependencyException.Kind.UNAVAILABLE, 503, "no answer");
            when(notepads.definition(eq(WDN_CODE), any(), any())).thenThrow(unavailable);

            assertThatThrownBy(() -> check(List.of(line(FINE, "FINE"), line(WDN, WDN_CODE)), mode)).isSameAs(unavailable);
            verifyNoInteractions(recorder);
        }

        @Test
        void check_in_off_should_not_be_affected_by_a_notepad_outage() {
            when(notepads.definition(any(), any(), any())).thenThrow(new CpDependencyException("referencedata",
                    CpDependencyException.Kind.UNAVAILABLE, 503, "no answer"));

            assertThatCode(() -> check(List.of(line(WDN, WDN_CODE)), TemplateValidationMode.OFF))
                    .doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("Bulk guards in every mode (FR-013)")
    class Guards {

        @ParameterizedTest
        @EnumSource(TemplateValidationMode.class)
        void check_of_a_line_out_of_the_bulk_group_and_a_financial_line_should_be_template_invalid(
                final TemplateValidationMode mode) {
            final TemplateRefusedException refused = refusal(List.of(line(OTHER, "OTHER"), line(FINE, "FINE"),
                    line(UNKNOWN, "GONE")), mode);

            assertThat(refused.getCode()).isEqualTo(TemplateRefusedException.Code.TEMPLATE_INVALID);
            assertThat(refused.getProblems()).extracting(TemplateProblem::lineIndex, TemplateProblem::check)
                    .containsExactly(tuple(0, TemplateCheck.NOT_BULK_RESULT), tuple(1, TemplateCheck.FINANCIAL_RESULT),
                            tuple(2, TemplateCheck.NOT_BULK_RESULT));
        }

        @ParameterizedTest
        @EnumSource(TemplateValidationMode.class)
        void check_of_a_template_that_passes_every_check_should_refuse_nothing_and_record_nothing(
                final TemplateValidationMode mode) {
            assertThatCode(() -> check(List.of(line(WDN, WDN_CODE, List.of(intPrompt("12")))), mode))
                    .doesNotThrowAnyException();
            verify(recorder, times(0)).difference(any());
        }
    }

    @Nested
    @DisplayName("Consistency differences: refused in enforce, recorded in log-only (FR-015, FR-016)")
    class Consistency {

        private final TemplateLine relabelled = relabelled(line(WDN, WDN_CODE), "Not the label");

        @Test
        void check_in_enforce_should_refuse_a_difference_with_its_values() {
            final TemplateRefusedException refused = refusal(List.of(relabelled), TemplateValidationMode.ENFORCE);

            assertThat(refused.getCode()).isEqualTo(TemplateRefusedException.Code.TEMPLATE_INVALID);
            assertThat(refused.getProblems()).containsExactly(new TemplateProblem(0, TemplateCheck.LINE_FIELD,
                    "resultLabel", "Label WDN", "Not the label", HEARING_DATE));
            verifyNoInteractions(recorder);
        }

        @Test
        void check_in_log_only_should_accept_and_record_each_difference_once_without_values() {
            assertThatCode(() -> check(List.of(relabelled, line(WDN, WDN_CODE, List.of(intPrompt("x")))),
                    TemplateValidationMode.LOG_ONLY)).doesNotThrowAnyException();

            final ArgumentCaptor<TemplateDifference> recorded = ArgumentCaptor.forClass(TemplateDifference.class);
            verify(recorder, times(2)).difference(recorded.capture());
            assertThat(recorded.getAllValues()).containsExactly(
                    new TemplateDifference(0, TemplateCheck.LINE_FIELD, "resultLabel", HEARING_DATE, REFERENCE),
                    new TemplateDifference(1, TemplateCheck.PROMPT_VALUE, "prompts[0].value", HEARING_DATE, REFERENCE));
        }

        @Test
        void check_in_log_only_should_record_the_differences_before_refusing_a_guard_with_the_guard_alone() {
            final TemplateRefusedException refused = refusal(List.of(relabelled, line(FINE, "FINE")),
                    TemplateValidationMode.LOG_ONLY);

            assertThat(refused.getProblems()).extracting(TemplateProblem::lineIndex, TemplateProblem::check)
                    .containsExactly(tuple(1, TemplateCheck.FINANCIAL_RESULT));
            verify(recorder).difference(
                    new TemplateDifference(0, TemplateCheck.LINE_FIELD, "resultLabel", HEARING_DATE, REFERENCE));
        }

        @Test
        void check_in_enforce_should_list_every_problem_in_line_order_then_the_plans_check_order() {
            final TemplateLine first = relabelled(line(WDN, WDN_CODE, List.of(intPrompt("x"))), "Wrong");
            final TemplateLine repeat = withId(relabelled(line(OTHER, "OTHER"), "Also wrong"), first.lineId(),
                    List.of());

            final TemplateRefusedException refused = refusal(List.of(first, repeat), TemplateValidationMode.ENFORCE);

            assertThat(refused.getProblems())
                    .extracting(TemplateProblem::lineIndex, TemplateProblem::check, TemplateProblem::field)
                    .containsExactly(tuple(0, TemplateCheck.LINE_FIELD, "resultLabel"),
                            tuple(0, TemplateCheck.PROMPT_VALUE, "prompts[0].value"),
                            tuple(1, TemplateCheck.NOT_BULK_RESULT, "resultDefinitionId"),
                            tuple(1, TemplateCheck.LINE_FIELD, "resultLabel"),
                            tuple(1, TemplateCheck.TEMPLATE_LINK, "lineId"));
        }

        @Test
        void check_should_judge_no_prompt_of_a_line_whose_notepad_definition_is_not_its_own() {
            when(notepads.definition(eq(WDN_CODE), any(), any())).thenReturn(notepad(OTHER, List.of(), List.of()));
            final TemplateLine line = line(WDN, WDN_CODE, List.of(intPrompt("x")));

            final TemplateRefusedException refused = refusal(List.of(line), TemplateValidationMode.ENFORCE);

            assertThat(refused.getProblems()).containsExactly(new TemplateProblem(0, TemplateCheck.LINE_FIELD,
                    "resultDefinitionId", OTHER.toString(), WDN.toString(), HEARING_DATE));
        }

        @Test
        void check_should_exempt_a_line_in_an_optional_branch_from_the_required_prompt_rule() {
            final TemplateLine child = line(CHILD, "CHILD");
            final TemplateLine parent = withId(line(PARENT, "PARENT"), UUID.randomUUID(), List.of(child.lineId()));

            assertThatCode(() -> check(List.of(parent, child), TemplateValidationMode.ENFORCE))
                    .doesNotThrowAnyException();
        }

        @Test
        void check_should_require_the_prompts_of_a_line_outside_an_optional_branch() {
            final TemplateRefusedException refused = refusal(List.of(line(CHILD, "CHILD")),
                    TemplateValidationMode.ENFORCE);

            assertThat(refused.getProblems()).extracting(TemplateProblem::lineIndex, TemplateProblem::check,
                    TemplateProblem::field).containsExactly(tuple(0, TemplateCheck.PROMPT, "prompts"));
        }

        @Test
        void check_should_judge_the_template_links_and_structure_in_enforce() {
            final TemplateLine child = line(WDN, WDN_CODE);
            final TemplateLine parent = withId(line(PARENT, "PARENT"), UUID.randomUUID(),
                    List.of(child.lineId(), UUID.randomUUID()));

            final TemplateRefusedException refused = refusal(List.of(parent, child), TemplateValidationMode.ENFORCE);

            assertThat(refused.getProblems()).extracting(TemplateProblem::lineIndex, TemplateProblem::check,
                    TemplateProblem::field).contains(tuple(0, TemplateCheck.TEMPLATE_LINK, "childLineIds[1]"),
                    tuple(0, TemplateCheck.STRUCTURE, "childLineIds[0]"));
        }

        @Test
        void check_should_refuse_a_line_its_result_definition_excludes_from_results_in_enforce() {
            definitions.put(WDN, new ResultDefinitionFacts(WDN, WDN_CODE, "Label " + WDN_CODE, ResultLevel.OFFENCE, "F",
                    "N", List.of(BULK_GROUP), true));

            final TemplateRefusedException refused = refusal(List.of(line(WDN, WDN_CODE)), TemplateValidationMode.ENFORCE);

            assertThat(refused.getCode()).isEqualTo(TemplateRefusedException.Code.TEMPLATE_INVALID);
            assertThat(refused.getProblems()).containsExactly(new TemplateProblem(0, TemplateCheck.STRUCTURE,
                    "resultDefinitionId", null, WDN.toString(), HEARING_DATE));
        }

        @Test
        void check_should_read_the_definitions_before_the_notepads() {
            check(List.of(line(WDN, WDN_CODE)), TemplateValidationMode.ENFORCE);

            final InOrder order = inOrder(resultDefinitions, notepads);
            order.verify(resultDefinitions).validOn(any(), anySet(), any());
            order.verify(notepads).definition(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("The reads counted for the submit summary (plan: Logging)")
    class Calls {

        @Test
        void check_in_enforce_should_count_one_definitions_read_and_one_notepad_read_per_short_code() {
            final SubmitCalls calls = new SubmitCalls();

            // The line with no definition on the date refuses the submit; its reads are counted all the same.
            catchThrowable(() -> checker.check(List.of(line(WDN, WDN_CODE), line(WDN, WDN_CODE), line(PARENT, "PARENT"),
                    line(UNKNOWN, "X")), HEARING_DATE, TemplateValidationMode.LOG_ONLY, REFERENCE, CALLER, calls));

            assertThat(calls.counts()).isEqualTo(Map.of(SubmitCalls.REFERENCE_DATA, 3));
        }

        @Test
        void check_in_off_should_count_the_definitions_read_only() {
            final SubmitCalls calls = new SubmitCalls();

            checker.check(List.of(line(WDN, WDN_CODE)), HEARING_DATE, TemplateValidationMode.OFF, REFERENCE, CALLER,
                    calls);

            assertThat(calls.counts()).isEqualTo(Map.of(SubmitCalls.REFERENCE_DATA, 1));
        }

        @Test
        void check_refused_should_still_count_every_read_it_asked_for() {
            final SubmitCalls calls = new SubmitCalls();
            when(notepads.definition(eq(WDN_CODE), eq(HEARING_DATE), eq(CALLER))).thenThrow(new CpDependencyException(
                    "referencedata", CpDependencyException.Kind.UNAVAILABLE, 503, "no answer"));

            assertThat(catchThrowable(() -> checker.check(List.of(line(WDN, WDN_CODE)), HEARING_DATE,
                    TemplateValidationMode.ENFORCE, REFERENCE, CALLER, calls))).isInstanceOf(CpDependencyException.class);
            assertThat(calls.counts()).isEqualTo(Map.of(SubmitCalls.REFERENCE_DATA, 2));
        }
    }
}

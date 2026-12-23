package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import uk.gov.hmcts.cp.bulkresulting.search.BoundedParallel;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitCalls;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.template.port.NotepadDefinitions;
import uk.gov.hmcts.cp.bulkresulting.template.port.ResultDefinitions;
import uk.gov.hmcts.cp.bulkresulting.template.port.TemplateCheckRecorder;

/**
 * The template step of the submit (FR-012 to FR-019; plan, Order of work step 10), in order:
 * <ol>
 *   <li>read 1, in every mode: the result definitions valid on the hearing date for the template's
 *       distinct ids. Should it fail, the next-hearing check ({@link NextHearingCheck}) is decided on
 *       the sent short codes alone: a line sent as AECB or a next-hearing code refuses as
 *       {@code AECB_NOT_SUPPORTED}, naming only those lines (with no expected value), so a read 1
 *       failure never answers such a template (dev team decision, 22 Dec 2026); with no such line the
 *       failure is passed on;</li>
 *   <li>the next-hearing check with read 1, decided first and alone: a line whose sent short code, or
 *       whose definition on the date, is a next-hearing result refuses as {@code AECB_NOT_SUPPORTED},
 *       naming every such line and only those (FR-017);</li>
 *   <li>read 2, in {@code enforce} and {@code log-only} only: the notepad definition once per distinct
 *       short code of the lines that have a definition on the date, as the definition names it, at most
 *       the configured number in flight;</li>
 *   <li>the bulk guards ({@link BulkGuards}) in every mode, and in {@code enforce} and {@code log-only}
 *       the consistency checks ({@link LineFieldCheck}, {@link PromptCheck}, {@link PromptValueCheck},
 *       {@link TemplateLinkCheck}, {@link StructureCheck}).</li>
 * </ol>
 * A failed read refuses the submit as its port reports it, before any check is judged, so even when a
 * guard would also refuse. In {@code log-only} each consistency difference goes to the
 * {@link TemplateCheckRecorder} once, without its values, before the answer, whether the submit is then
 * accepted or refused. {@code TEMPLATE_INVALID} lists the guards' problems in every mode and the
 * consistency problems in {@code enforce}, in line order, then in the plan's check order
 * ({@link #CHECK_ORDER}), then in the order each check names them. The template is never changed.
 */
public class TemplateChecker {

    /**
     * The order problems of one line are listed in: the plan's (template checks, Problems), the bulk
     * guards first, then the consistency checks as FR-015 names them. It differs from the contract
     * enum's order, which puts {@code TEMPLATE_LINK} before {@code NEXT_HEARING_RESULT}.
     */
    public static final List<TemplateCheck> CHECK_ORDER = List.of(TemplateCheck.NEXT_HEARING_RESULT,
            TemplateCheck.NOT_BULK_RESULT, TemplateCheck.FINANCIAL_RESULT, TemplateCheck.LINE_FIELD,
            TemplateCheck.PROMPT, TemplateCheck.PROMPT_VALUE, TemplateCheck.TEMPLATE_LINK, TemplateCheck.STRUCTURE);
    private static final Comparator<TemplateProblem> PROBLEM_ORDER = Comparator
            .comparingInt(TemplateProblem::lineIndex)
            .thenComparingInt(problem -> CHECK_ORDER.indexOf(problem.check()));

    private final ResultDefinitions resultDefinitions;
    private final NotepadDefinitions notepadDefinitions;
    private final TemplateCheckRecorder recorder;
    private final BoundedParallel parallel;

    /**
     * Creates the checker.
     *
     * @param resultDefinitions  reference data's result definitions on the hearing date (read 1)
     * @param notepadDefinitions reference data's notepad definitions (read 2)
     * @param recorder           where {@code log-only} differences go
     * @param parallel           bounded parallel notepad reads
     */
    public TemplateChecker(final ResultDefinitions resultDefinitions, final NotepadDefinitions notepadDefinitions,
                           final TemplateCheckRecorder recorder, final BoundedParallel parallel) {
        this.resultDefinitions = resultDefinitions;
        this.notepadDefinitions = notepadDefinitions;
        this.recorder = recorder;
        this.parallel = parallel;
    }

    /**
     * Checks the template; returns when the submit may proceed.
     *
     * @param template    the template's lines, in order
     * @param hearingDate the hearing date
     * @param mode        the template check mode in force
     * @param reference   the batch's telemetry reference: its {@code bulkId}, or its {@code batch_ref}
     *                    when withheld
     * @param caller      the submitter
     * @throws TemplateRefusedException when the template refuses the submit
     * @throws CpDependencyException    when read 1 or read 2 gives no usable answer
     */
    public void check(final List<TemplateLine> template, final LocalDate hearingDate,
                      final TemplateValidationMode mode, final UUID reference, final CallerContext caller) {
        check(template, hearingDate, mode, reference, caller, new SubmitCalls());
    }

    /**
     * Checks the template, counting each reference data read it asks for in {@code calls}.
     *
     * @param template    the template's lines, in order
     * @param hearingDate the hearing date
     * @param mode        the template check mode in force
     * @param reference   the batch's telemetry reference
     * @param caller      the submitter
     * @param calls       the submit's call counts
     * @throws TemplateRefusedException when the template refuses the submit
     * @throws CpDependencyException    when read 1 or read 2 gives no usable answer
     */
    public void check(final List<TemplateLine> template, final LocalDate hearingDate,
                      final TemplateValidationMode mode, final UUID reference, final CallerContext caller,
                      final SubmitCalls calls) {
        final Set<UUID> ids = template.stream().map(TemplateLine::resultDefinitionId).filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        calls.count(SubmitCalls.REFERENCE_DATA);
        final Map<UUID, ResultDefinitionFacts> definitions;
        try {
            definitions = resultDefinitions.validOn(hearingDate, ids, caller);
        } catch (final CpDependencyException readFailed) {
            // With read 1 failed, a sent next-hearing short code still answers AECB_NOT_SUPPORTED, so a read 1
            // failure never answers such a template; otherwise the failure is passed on.
            refuseNextHearing(NextHearingCheck.problems(template, Map.of(), hearingDate));
            throw readFailed;
        }
        refuseNextHearing(NextHearingCheck.problems(template, definitions, hearingDate));
        final List<TemplateProblem> differences = mode == TemplateValidationMode.OFF
                ? List.of() : ordered(consistency(template, definitions, hearingDate, caller, calls));
        final List<TemplateProblem> refusing = new ArrayList<>(BulkGuards.problems(template, definitions, hearingDate));
        if (mode == TemplateValidationMode.ENFORCE) {
            refusing.addAll(differences);
        } else {
            differences.forEach(difference -> recorder.difference(new TemplateDifference(difference.lineIndex(),
                    difference.check(), difference.field(), hearingDate, reference)));
        }
        if (!refusing.isEmpty()) {
            throw new TemplateRefusedException(TemplateRefusedException.Code.TEMPLATE_INVALID, ordered(refusing));
        }
    }

    private static void refuseNextHearing(final List<TemplateProblem> nextHearing) {
        if (!nextHearing.isEmpty()) {
            throw new TemplateRefusedException(TemplateRefusedException.Code.AECB_NOT_SUPPORTED, nextHearing);
        }
    }

    /** The consistency problems of FR-015, after reading each line's notepad definition (read 2). */
    private List<TemplateProblem> consistency(final List<TemplateLine> template,
                                              final Map<UUID, ResultDefinitionFacts> definitions,
                                              final LocalDate hearingDate, final CallerContext caller,
                                              final SubmitCalls calls) {
        final List<ResultDefinitionFacts> lineDefinitions = new ArrayList<>(template.size());
        template.forEach(line -> lineDefinitions.add(
                line.resultDefinitionId() == null ? null : definitions.get(line.resultDefinitionId())));
        final List<NotepadDefinition> notepads = notepads(lineDefinitions, hearingDate, caller, calls);
        final Set<Integer> optionalBranch = StructureCheck.inOptionalBranch(template, notepads);
        final List<TemplateProblem> problems = new ArrayList<>();
        for (int index = 0; index < template.size(); index++) {
            final ResultDefinitionFacts definition = lineDefinitions.get(index);
            if (definition != null) {
                final TemplateLine line = template.get(index);
                final NotepadDefinition notepad = notepads.get(index);
                problems.addAll(LineFieldCheck.problems(index, line, definition, notepad, hearingDate));
                if (LineFieldCheck.comparable(line, notepad)) {
                    problems.addAll(PromptCheck.problems(index, line, notepad, optionalBranch.contains(index),
                            hearingDate));
                    problems.addAll(PromptValueCheck.problems(index, line, notepad, hearingDate));
                }
            }
        }
        problems.addAll(TemplateLinkCheck.problems(template, hearingDate));
        problems.addAll(StructureCheck.problems(template, notepads, lineDefinitions, hearingDate));
        return problems;
    }

    /**
     * Each line's notepad definition, read once per distinct short code as its definition names it;
     * null for a line with no definition on the date.
     */
    private List<NotepadDefinition> notepads(final List<ResultDefinitionFacts> lineDefinitions,
                                             final LocalDate hearingDate, final CallerContext caller,
                                             final SubmitCalls calls) {
        final List<String> shortCodes = List.copyOf(lineDefinitions.stream().filter(Objects::nonNull)
                .map(ResultDefinitionFacts::shortCode).collect(Collectors.toCollection(LinkedHashSet::new)));
        final List<NotepadDefinition> read = parallel.map(shortCodes, shortCode -> {
            calls.count(SubmitCalls.REFERENCE_DATA);
            return notepadDefinitions.definition(shortCode, hearingDate, caller);
        });
        final Map<String, NotepadDefinition> byShortCode = new HashMap<>();
        for (int index = 0; index < shortCodes.size(); index++) {
            byShortCode.put(shortCodes.get(index), read.get(index));
        }
        final List<NotepadDefinition> notepads = new ArrayList<>(lineDefinitions.size());
        lineDefinitions.forEach(definition -> notepads.add(
                definition == null ? null : byShortCode.get(definition.shortCode())));
        return notepads;
    }

    private static List<TemplateProblem> ordered(final List<TemplateProblem> problems) {
        final List<TemplateProblem> ordered = new ArrayList<>(problems);
        ordered.sort(PROBLEM_ORDER);
        return List.copyOf(ordered);
    }
}

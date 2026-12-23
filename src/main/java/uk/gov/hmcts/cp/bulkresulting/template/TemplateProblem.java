package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;

/**
 * One problem a template check found (FR-017). Its values appear only in the answer to the submitter,
 * never in a log line: telemetry takes a {@code TemplateDifference}, which carries none.
 *
 * @param lineIndex   the line's zero-based index in the template
 * @param check       the check failed
 * @param field       the field or prompt concerned, for example {@code resultLabel},
 *                    {@code prompts[2].value} or {@code childLineIds[0]}
 * @param expected    what reference data gives for the hearing date; null where none applies
 * @param sent        the value sent; null where none applies
 * @param hearingDate the hearing date the template was checked for
 */
public record TemplateProblem(int lineIndex, TemplateCheck check, String field, String expected, String sent,
                              LocalDate hearingDate) {
}

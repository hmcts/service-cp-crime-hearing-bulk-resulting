package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.UUID;

/**
 * One prompt of a template line, as the hearing user interface sends it. Prompt values are kept only
 * in the stored template and in the answer to the submitter, never in a log line.
 *
 * @param id         the prompt choice's code
 * @param promptRef  the prompt reference
 * @param label      the label
 * @param value      the value, if any
 * @param welshValue the Welsh value, if any
 */
public record TemplatePrompt(UUID id, String promptRef, String label, String value, String welshValue) {
}

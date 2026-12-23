package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.UUID;

/**
 * One consistency difference found in {@code log-only} mode (FR-016), as telemetry receives it: never
 * an expected or sent value, which appear only in the answer to the submitter (FR-017, FR-033).
 *
 * @param lineIndex   the line's zero-based index in the template
 * @param check       the check failed
 * @param field       the field or prompt concerned, for example {@code prompts[2].value}
 * @param hearingDate the hearing date the template was checked for
 * @param reference   the batch's telemetry reference: its {@code bulkId}, or its {@code batch_ref} when
 *                    the {@code bulkId} is withheld (FR-033a)
 */
public record TemplateDifference(int lineIndex, TemplateCheck check, String field, LocalDate hearingDate,
                                 UUID reference) {
}

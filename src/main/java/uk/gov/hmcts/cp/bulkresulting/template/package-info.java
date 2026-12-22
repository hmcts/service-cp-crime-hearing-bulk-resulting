/**
 * The template rules of 003-batch-submit (FR-012 to FR-019): the template check mode setting, read at
 * start-up and recorded on every batch (FR-016, FR-024); the individual checks as pure functions over
 * the template and reference data's answers, each naming its {@code TemplateProblem}s:
 * {@code NextHearingCheck} (FR-014), {@code BulkGuards} (FR-013), {@code LineFieldCheck},
 * {@code PromptCheck}, {@code PromptValueCheck}, {@code TemplateLinkCheck} and {@code StructureCheck}
 * (FR-015), {@code TemplateLinkCheck} also applied by 004's template pass to the stored template (004
 * FR-026a); and {@code TemplateChecker}, the submit's template step, which reads reference data through
 * the ports in {@code template.port} and applies the checks by mode, refusing with
 * {@code TemplateRefusedException} and handing {@code log-only} differences to the
 * {@code TemplateCheckRecorder}. May depend on {@code submit} (the template line and level),
 * {@code template.port}, {@code search.port} (the caller and the dependency failure) and
 * {@code search}'s {@code BoundedParallel}; never on HTTP, JDBC, Spring Web or generated contract types.
 *
 * <p>Every check of FR-012 to FR-018 and both reference data reads they need (the result definitions by
 * ids and the notepad definition per short code, through {@code cp}'s {@code ReferenceDataClient} and
 * {@code NotepadDefinitionsClient}) are built, so the submit's {@code bulkresulting.submit.enabled}
 * ({@code BULK_SUBMIT_ENABLED}) may be set true once this feature is on {@code main} and its final gate
 * has passed; its default stays false.
 */
package uk.gov.hmcts.cp.bulkresulting.template;

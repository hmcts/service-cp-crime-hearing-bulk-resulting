/**
 * The template rules of 003-batch-submit. Built: the template check mode setting, read at start-up
 * and recorded on every batch (FR-016, FR-024), and {@code TemplateLinkCheck}, FR-015's
 * {@code TEMPLATE_LINK} check as a pure function, which 004's template pass applies to the stored
 * template (004 FR-026a). The individual checks are built as pure functions over the template and
 * reference data's answers: {@code NextHearingCheck} (FR-014), {@code BulkGuards} (FR-013),
 * {@code LineFieldCheck}, {@code PromptCheck}, {@code PromptValueCheck}, {@code TemplateLinkCheck}'s
 * problems and {@code StructureCheck} (FR-015), each naming its {@code TemplateProblem}s. They are not
 * yet applied at submit: the checker that orders them by mode (FR-016, FR-017, FR-019) is not built,
 * so no submit answer depends on them. Depends only on {@code submit} (the template line and level).
 */
package uk.gov.hmcts.cp.bulkresulting.template;

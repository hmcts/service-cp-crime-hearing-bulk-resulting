/**
 * The template rules of 003-batch-submit. Built: the template check mode setting, read at start-up
 * and recorded on every batch (FR-016, FR-024), and {@code TemplateLinkCheck}, FR-015's
 * {@code TEMPLATE_LINK} check as a pure function, which 004's template pass applies to the stored
 * template (004 FR-026a). The submit's checks themselves (FR-012 to FR-018) are not built yet.
 * Depends only on {@code submit} (the template line).
 */
package uk.gov.hmcts.cp.bulkresulting.template;

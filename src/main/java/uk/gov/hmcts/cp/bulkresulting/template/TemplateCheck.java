package uk.gov.hmcts.cp.bulkresulting.template;

/**
 * The template check a line failed (FR-013 to FR-015), in the contract's order. The bulk checks
 * ({@link #NOT_BULK_RESULT}, {@link #FINANCIAL_RESULT}, {@link #NEXT_HEARING_RESULT}) are made in every
 * template check mode; the others compare the template with reference data, or check its own links,
 * in {@code enforce} and {@code log-only} only.
 */
public enum TemplateCheck {
    /** The result has no definition on the hearing date in the {@code BulkResulting} group. */
    NOT_BULK_RESULT,
    /** The result is financial. */
    FINANCIAL_RESULT,
    /** A template link is broken: a repeated line id, a link to no line, a second parent or a cycle. */
    TEMPLATE_LINK,
    /** An AECB or next-hearing result, refused as {@code AECB_NOT_SUPPORTED}. */
    NEXT_HEARING_RESULT,
    /** A line field differs from the result's definition. */
    LINE_FIELD,
    /** A prompt does not belong to the definition, repeats or is missing. */
    PROMPT,
    /** A prompt value is not valid for its prompt. */
    PROMPT_VALUE,
    /** A child rule of the definitions is broken, or a result is excluded from results. */
    STRUCTURE
}

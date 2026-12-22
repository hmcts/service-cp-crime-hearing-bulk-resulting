package uk.gov.hmcts.cp.bulkresulting.template;

import java.io.Serial;
import java.util.List;

/**
 * The template refuses the whole submit (400, FR-013 to FR-017): {@code AECB_NOT_SUPPORTED} naming each
 * AECB or next-hearing line, or {@code TEMPLATE_INVALID} listing every problem found. The problems
 * carry the values sent and expected for the answer to the submitter; the message carries none.
 */
public class TemplateRefusedException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    /** The refusal code, as the contract names it. */
    public enum Code {
        /** A template with an AECB or next-hearing line (FR-014). */
        AECB_NOT_SUPPORTED,
        /** A template failing a bulk guard, or a consistency check in {@code enforce} (FR-013, FR-015). */
        TEMPLATE_INVALID
    }

    private final Code code;
    private final List<TemplateProblem> problems;

    /**
     * Creates the exception.
     *
     * @param code     the refusal code
     * @param problems the problems, in the order they are answered
     */
    public TemplateRefusedException(final Code code, final List<TemplateProblem> problems) {
        super("The template was refused as " + code);
        this.code = code;
        this.problems = List.copyOf(problems);
    }

    public Code getCode() {
        return code;
    }

    public List<TemplateProblem> getProblems() {
        return problems;
    }
}

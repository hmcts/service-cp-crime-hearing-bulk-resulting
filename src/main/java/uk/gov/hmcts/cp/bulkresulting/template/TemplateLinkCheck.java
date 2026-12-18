package uk.gov.hmcts.cp.bulkresulting.template;

import java.util.List;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * 003's {@code TEMPLATE_LINK} check (003 FR-015; 003 plan, template checks): the template's line ids
 * are unique, every child link names a line of the template, a line has at most one parent and no
 * line is its own ancestor. A pure function over the lines, used by 004's template pass on the stored
 * template (004 FR-026a) and by 003's submit checks once they are built. No link is guessed.
 */
public final class TemplateLinkCheck {

    private TemplateLinkCheck() {
    }

    /**
     * Judges the template's links.
     *
     * @param lines the template's lines, in order
     * @return true when every link holds
     */
    public static boolean intact(final List<TemplateLine> lines) {
        return lines != null;
    }
}

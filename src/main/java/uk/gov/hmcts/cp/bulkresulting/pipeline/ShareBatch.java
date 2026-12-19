package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.util.List;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * What the share reads of its batch (003 FR-024): the stored template, in order, and the clerk profile.
 * Its text form carries the line count only.
 *
 * @param template the template lines, in order
 * @param clerk    the clerk profile
 */
public record ShareBatch(List<TemplateLine> template, CourtClerk clerk) {

    /**
     * Copies the list.
     *
     * @param template the template
     * @param clerk    the clerk
     */
    public ShareBatch {
        template = List.copyOf(template);
    }

    @Override
    public String toString() {
        return "ShareBatch[lines=" + template.size() + "]";
    }
}

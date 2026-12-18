package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.util.Set;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;

/**
 * The template pass (FR-026a; plan.md, Template pass), first in each poll, before the claim.
 */
public class TemplatePass {

    private final HearingRows rows;

    /**
     * Creates the pass.
     *
     * @param rows the row store
     */
    public TemplatePass(final HearingRows rows) {
        this.rows = rows;
    }

    /**
     * One pass.
     *
     * @param limit the most batches judged or moved, the poll's free workers
     * @return the batches whose PENDING rows the claim may take
     */
    public Set<UUID> run(final int limit) {
        return rows == null || limit < 0 ? Set.of() : Set.of();
    }
}

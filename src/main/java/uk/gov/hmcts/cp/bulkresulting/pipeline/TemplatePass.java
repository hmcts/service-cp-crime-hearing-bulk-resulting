package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateLinkCheck;

/**
 * The template pass (FR-026a; plan.md, Template pass), first in each poll, before the claim: the
 * distinct batches with due PENDING rows no live claim holds, in the claim's order and up to the
 * poll's free workers, are each judged once with 003's {@link TemplateLinkCheck} on the stored
 * template, the answer kept for the instance's life (a stored template never changes). A batch whose
 * links are broken has its due PENDING rows moved by the store to TECHNICAL_FAILURE (TEMPLATE_LINK)
 * with no claim, no slot and no call, so the move never waits for a slot; only the batches judged
 * intact are admitted to the claim, so a row of a broken or unjudged batch is never claimed. Logs the
 * batch's log reference and the count only.
 */
public class TemplatePass {

    private static final Logger LOGGER = LoggerFactory.getLogger(TemplatePass.class);

    private final HearingRows rows;
    private final Map<UUID, Boolean> judged = new ConcurrentHashMap<>();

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
        final Set<UUID> admitted = new LinkedHashSet<>();
        for (final DueBatch batch : rows.duePendingBatches(limit, Set.of())) {
            if (judged.computeIfAbsent(batch.bulkId(),
                    bulkId -> rows.storedTemplate(bulkId).map(TemplateLinkCheck::intact).orElse(true))) {
                admitted.add(batch.bulkId());
            } else {
                final int moved = rows.failTemplateLink(batch.bulkId());
                if (moved > 0) {
                    LOGGER.warn("Template links broken: batch={}, rows moved to TECHNICAL_FAILURE (TEMPLATE_LINK)={}",
                            batch.logRef(), moved);
                }
            }
        }
        return admitted;
    }
}

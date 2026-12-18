package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateLinkCheck;

/**
 * The template pass (FR-026a; plan.md, Template pass), first in each poll, before the claim: the
 * distinct batches with due PENDING rows no live claim holds that this instance has not yet judged
 * (and those it judged broken, whose rows are still to move), in the claim's order and up to the
 * poll's workers, are listed; each batch is judged once with 003's {@link TemplateLinkCheck} on the
 * stored template, the answer kept for the instance's life (a stored template never changes). A
 * batch whose links are broken has its due PENDING rows moved by the store to TECHNICAL_FAILURE
 * (TEMPLATE_LINK) with no claim, no slot and no call, so the move never waits for a slot. Every batch
 * judged intact, in this pass or an earlier one, is admitted to the claim, so a row of a broken or
 * unjudged batch is never claimed, and batches judged intact that wait for a slot never fill the list.
 * A stored template that cannot be read is a store fault kept to its batch: logged once with the
 * batch's log reference, never admitted, never moved, never read again by this instance. Logs the
 * batch's log reference and the count only.
 */
public class TemplatePass {

    private static final Logger LOGGER = LoggerFactory.getLogger(TemplatePass.class);

    private final HearingRows rows;
    private final Map<UUID, Verdict> judged = new ConcurrentHashMap<>();

    /** A batch's stored template, as judged. */
    private enum Verdict {
        INTACT, BROKEN, UNREADABLE
    }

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
     * @param limit the most batches judged or moved, the poll's workers
     * @return the batches whose PENDING rows the claim may take: every batch judged intact
     */
    public Set<UUID> run(final int limit) {
        for (final DueBatch batch : rows.duePendingBatches(limit, having(Verdict.INTACT, Verdict.UNREADABLE))) {
            final Verdict verdict = judged.computeIfAbsent(batch.bulkId(), bulkId -> judge(batch));
            if (verdict == Verdict.BROKEN) {
                final int moved = rows.failTemplateLink(batch.bulkId());
                if (moved > 0) {
                    LOGGER.warn("Template links broken: batch={}, rows moved to TECHNICAL_FAILURE (TEMPLATE_LINK)={}",
                            batch.logRef(), moved);
                }
            }
        }
        return having(Verdict.INTACT);
    }

    private Verdict judge(final DueBatch batch) {
        final Verdict verdict = rows.storedTemplate(batch.bulkId())
                .map(lines -> TemplateLinkCheck.intact(lines) ? Verdict.INTACT : Verdict.BROKEN)
                .orElse(Verdict.UNREADABLE);
        if (verdict == Verdict.UNREADABLE) {
            LOGGER.error("Stored template unreadable: batch={}; its PENDING rows are not claimed", batch.logRef());
        }
        return verdict;
    }

    private Set<UUID> having(final Verdict... verdicts) {
        final Set<Verdict> wanted = Set.of(verdicts);
        return judged.entrySet().stream().filter(entry -> wanted.contains(entry.getValue())).map(Map.Entry::getKey)
                .collect(Collectors.toUnmodifiableSet());
    }
}

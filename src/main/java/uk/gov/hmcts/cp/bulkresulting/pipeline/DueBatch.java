package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.util.UUID;

/**
 * A batch with due PENDING rows no live claim holds, as the template pass lists it.
 *
 * @param bulkId the batch
 * @param logRef the batch's reference for logs: its {@code batch_ref}, else the bulkId (003 FR-033a)
 */
public record DueBatch(UUID bulkId, UUID logRef) {
}

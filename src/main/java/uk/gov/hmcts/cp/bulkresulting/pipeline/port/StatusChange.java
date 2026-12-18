package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;

/**
 * One hearing row's status change, as the hooks receive it (007 hook-calls.md): identifiers and
 * bounded values only, never a person's id, a name or a body.
 *
 * @param writer        who wrote it ({@code worker} for 004)
 * @param bulkRef       the batch
 * @param hearingId     the hearing
 * @param fromStatus    the status before
 * @param toStatus      the status after
 * @param step          the row's step at the change, or null when not read
 * @param attempt       the attempt, from 1, or 0 when never claimed
 * @param commandRef    the command reference, or null: 004 does not build it yet (plan.md, CommandRef)
 * @param failureCode   the failure code, or null
 * @param failureDetail the bounded failure detail written with the change (data-model.md), or null
 */
public record StatusChange(String writer, BulkRef bulkRef, UUID hearingId, String fromStatus, String toStatus,
                           Step step, int attempt, String commandRef, String failureCode, String failureDetail) {

    /** 004's writer. */
    public static final String WORKER = "worker";
}

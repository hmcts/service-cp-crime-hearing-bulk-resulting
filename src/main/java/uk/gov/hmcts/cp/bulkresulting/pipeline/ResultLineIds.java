package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.stream.IntStream;

/**
 * Bulk's result line ids (FR-024): the same on every replay, and recognisable on a hearing as this
 * batch's (plan.md, "This batch's line").
 */
public final class ResultLineIds {

    private ResultLineIds() {
    }

    /**
     * The id of one template line's copy on one offence.
     *
     * @param bulkId            the batch
     * @param hearingId         the hearing
     * @param offenceId         the offence
     * @param templateLineIndex the template line's index, from 0
     * @return the type-3 UUID
     */
    public static UUID lineId(final UUID bulkId, final UUID hearingId, final UUID offenceId, final int templateLineIndex) {
        return UUID.nameUUIDFromBytes(("bulkresulting:" + bulkId + ":" + hearingId + ":" + offenceId + ":"
                + templateLineIndex).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Whether a line is this batch's.
     *
     * @param lineId            the line's id
     * @param bulkId            the batch
     * @param hearingId         the hearing
     * @param offenceId         the line's offence
     * @param templateLineCount the batch template's line count
     * @return true when the id is this batch's for that offence and some template line
     */
    public static boolean isThisBatchs(final UUID lineId, final UUID bulkId, final UUID hearingId,
                                       final UUID offenceId, final int templateLineCount) {
        return lineId != null && IntStream.range(0, templateLineCount)
                .anyMatch(index -> lineId.equals(lineId(bulkId, hearingId, offenceId, index)));
    }
}

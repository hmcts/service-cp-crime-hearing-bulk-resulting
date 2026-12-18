package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * One line of the share (FR-023): one copy of a template line on one offence, with this batch's line
 * id (FR-024). Its text form carries ids only, as the result's prompts and the clerk are never logged.
 *
 * @param resultLineId       this batch's line id for the offence and template line
 * @param childResultLineIds this batch's line ids of the template line's children, on the same offence
 * @param caseId             the offence's case
 * @param defendantId        the offence's defendant
 * @param masterDefendantId  the defendant's master defendant, or null
 * @param offenceId          the offence
 * @param result             the template line whose result fields and prompts the line keeps
 * @param orderedDate        the batch's hearing date
 * @param sharedDate         the date the share is sent (Europe/London)
 * @param delegatedPowers    the clerk profile
 */
public record ShareResultLine(UUID resultLineId, List<UUID> childResultLineIds, UUID caseId, UUID defendantId,
                              UUID masterDefendantId, UUID offenceId, TemplateLine result, LocalDate orderedDate,
                              LocalDate sharedDate, CourtClerk delegatedPowers) {

    /**
     * Copies the list.
     *
     * @param resultLineId       the line id
     * @param childResultLineIds the children's line ids
     * @param caseId             the case
     * @param defendantId        the defendant
     * @param masterDefendantId  the master defendant, or null
     * @param offenceId          the offence
     * @param result             the template line
     * @param orderedDate        the ordered date
     * @param sharedDate         the shared date
     * @param delegatedPowers    the clerk
     */
    public ShareResultLine {
        childResultLineIds = List.copyOf(childResultLineIds);
    }

    @Override
    public String toString() {
        return "ShareResultLine[resultLineId=" + resultLineId + ", offenceId=" + offenceId + "]";
    }
}

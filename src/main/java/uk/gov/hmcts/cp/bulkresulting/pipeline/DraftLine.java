package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * One line of the draft (FR-025; contracts/consumed-apis.md, Draft line and Relations): one copy of a
 * template line on one offence, with the same line id as the share's copy (FR-024). Its text form
 * carries ids only, as the result's prompts are never logged.
 *
 * @param resultLineId          this batch's line id for the offence and template line
 * @param childResultLineIds    this batch's line ids of the template line's children, on the same offence
 * @param ruleType              {@code standalone} for a line with no parent, else the child's rule type in
 *                              its parent definition
 * @param caseId                the offence's case
 * @param defendantId           the offence's defendant
 * @param masterDefendantId     the defendant's master defendant, or null
 * @param offenceId             the offence
 * @param result                the template line whose result fields the line keeps
 * @param resultDefinitionGroup the result definition's group, or null
 * @param prompts               the prompts in the draft's typed form, in template order
 * @param orderedDate           the batch's hearing date
 */
public record DraftLine(UUID resultLineId, List<UUID> childResultLineIds, String ruleType, UUID caseId,
                        UUID defendantId, UUID masterDefendantId, UUID offenceId, TemplateLine result,
                        String resultDefinitionGroup, List<DraftPrompt> prompts, LocalDate orderedDate) {

    /**
     * Copies the lists.
     *
     * @param resultLineId          the line id
     * @param childResultLineIds    the children's line ids
     * @param ruleType              the rule type
     * @param caseId                the case
     * @param defendantId           the defendant
     * @param masterDefendantId     the master defendant, or null
     * @param offenceId             the offence
     * @param result                the template line
     * @param resultDefinitionGroup the group
     * @param prompts               the prompts
     * @param orderedDate           the ordered date
     */
    public DraftLine {
        childResultLineIds = List.copyOf(childResultLineIds);
        prompts = List.copyOf(prompts);
    }

    @Override
    public String toString() {
        return "DraftLine[resultLineId=" + resultLineId + ", offenceId=" + offenceId + "]";
    }
}

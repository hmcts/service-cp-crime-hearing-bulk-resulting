package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.util.List;
import java.util.UUID;

/**
 * One result definition as reference data holds it on the hearing date, as far as the draft reads it
 * (contracts/consumed-apis.md, Reference data): its group, its prompts and its child definitions.
 *
 * @param id                    the result definition
 * @param resultDefinitionGroup the group, written on each draft line; null when absent
 * @param prompts               the definition's prompts
 * @param children              the definition's child rules ({@code resultDefinitionRules}): child and rule type
 */
public record ResultDefinition(UUID id, String resultDefinitionGroup, List<Prompt> prompts, List<Child> children) {

    /**
     * Copies the lists.
     *
     * @param id                    the result definition
     * @param resultDefinitionGroup the group
     * @param prompts               the prompts
     * @param children              the child definitions
     */
    public ResultDefinition {
        prompts = prompts == null ? List.of() : List.copyOf(prompts);
        children = children == null ? List.of() : List.copyOf(children);
    }

    /**
     * One prompt of the definition.
     *
     * @param id               the definition prompt's id
     * @param reference        the prompt's reference, matched to a template prompt's {@code promptRef}
     * @param type             the prompt's type ({@code TXT}, {@code DATE}, {@code NAMEADDRESS}, …)
     * @param referenceDataKey the key that groups the parts of a name and address; null when absent
     * @param componentLabel   the label of the group a part belongs to; null when absent
     */
    public record Prompt(UUID id, String reference, String type, String referenceDataKey, String componentLabel) {
    }

    /**
     * One child definition.
     *
     * @param childResultDefinitionId the child's result definition
     * @param ruleType                the rule type a child line is related to its parent by
     */
    public record Child(UUID childResultDefinitionId, String ruleType) {
    }
}

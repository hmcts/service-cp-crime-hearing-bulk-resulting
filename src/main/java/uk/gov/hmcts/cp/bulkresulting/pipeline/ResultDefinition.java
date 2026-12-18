package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * One result definition as reference data's notepad parse answers it for a short code on the hearing
 * date ({@code referencedata.notepad.parse-result-definition}, the answer the hearing user interface
 * builds its result form from), as far as the draft reads it (contracts/consumed-apis.md, Reference
 * data): its id, its group, its prompt choices and its child definitions.
 *
 * @param id                    the result definition ({@code resultDefinitionId})
 * @param resultDefinitionGroup the group, written on each draft line; null when absent
 * @param promptChoices         the definition's prompt choices ({@code promptChoices})
 * @param children              the definition's child definitions ({@code childResultDefinitions}): child and
 *                              rule type
 */
public record ResultDefinition(UUID id, String resultDefinitionGroup, List<PromptChoice> promptChoices,
                               List<Child> children) {

    /**
     * Copies the lists.
     *
     * @param id                    the result definition
     * @param resultDefinitionGroup the group
     * @param promptChoices         the prompt choices
     * @param children              the child definitions
     */
    public ResultDefinition {
        promptChoices = promptChoices == null ? List.of() : List.copyOf(promptChoices);
        children = children == null ? List.of() : List.copyOf(children);
    }

    /**
     * One prompt choice of the definition.
     *
     * @param code          the prompt choice's code (the definition prompt's id)
     * @param promptRef     the choice's reference, matched to a template prompt's {@code promptRef}
     * @param label         the choice's label
     * @param type          the prompt's type ({@code TXT}, {@code DATE}, {@code NAMEADDRESS}, …)
     * @param componentType the component the hearing user interface draws ({@code HCROOM}, {@code ONEOF}, …);
     *                      null when absent
     * @param hidden        whether the choice is {@code hidden}, which the hearing user interface types
     *                      {@code HIDDEN}
     * @param childRefs     the references of the choice's {@code children} (a name and address's parts, a
     *                      one-of's alternatives), in order
     */
    public record PromptChoice(UUID code, String promptRef, String label, String type, String componentType,
                               boolean hidden, List<String> childRefs) {

        private static final Set<String> NAME_AND_ADDRESS = Set.of("NAMEADDRESS", "ADDRESS");
        private static final String ONE_OF = "ONEOF";
        private static final String HIDDEN = "HIDDEN";

        /**
         * Copies the list.
         *
         * @param code          the code
         * @param promptRef     the reference
         * @param label         the label
         * @param type          the type
         * @param componentType the component type, or null
         * @param hidden        whether the choice is hidden
         * @param childRefs     the children's references
         */
        public PromptChoice {
            childRefs = childRefs == null ? List.of() : List.copyOf(childRefs);
        }

        /**
         * The type the hearing user interface gives the prompt, and so the draft, as its prompt choice patch
         * does: {@code HIDDEN} for a hidden choice, else the component type when there is one, else the type.
         *
         * @return the draft prompt's type
         */
        public String draftType() {
            final String draftType;
            if (hidden) {
                draftType = HIDDEN;
            } else if (componentType == null) {
                draftType = type;
            } else {
                draftType = componentType;
            }
            return draftType;
        }

        /**
         * The type of a name and address group in the draft: {@code HIDDEN} for a hidden choice, else the
         * choice's type.
         *
         * @return the group's type
         */
        public String groupType() {
            return hidden ? HIDDEN : type;
        }

        /**
         * Whether the choice is a name and address whose parts arrive as their own prompts.
         *
         * @return true for a {@code NAMEADDRESS} or {@code ADDRESS} choice with children
         */
        public boolean isNameAndAddress() {
            return NAME_AND_ADDRESS.contains(type) && !childRefs.isEmpty();
        }

        /**
         * Whether the choice is a one-of wrapper.
         *
         * @return true for a {@code ONEOF} component
         */
        public boolean isOneOf() {
            return ONE_OF.equals(componentType);
        }
    }

    /**
     * One child definition.
     *
     * @param childResultDefinitionId the child's result definition ({@code code})
     * @param ruleType                the rule type a child line is related to its parent by
     */
    public record Child(UUID childResultDefinitionId, String ruleType) {
    }
}

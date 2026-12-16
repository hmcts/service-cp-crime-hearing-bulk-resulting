package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.List;
import java.util.UUID;

/**
 * One result line of the template, in the share-line shape the hearing user interface builds for a
 * single hearing, with template-local line ids. Its index in the template is fixed.
 *
 * @param lineId                       the template-local line id
 * @param childLineIds                 template-local ids of its child lines, in order
 * @param resultDefinitionId           the result definition
 * @param shortCode                    the short code
 * @param resultLabel                  the label
 * @param level                        the level
 * @param category                     the category
 * @param nonStandaloneAncillaryResult the flag as sent; null when absent
 * @param autoPopulateBooleanResult    a result definition id; null when absent
 * @param prompts                      the prompts, in order
 */
public record TemplateLine(UUID lineId, List<UUID> childLineIds, UUID resultDefinitionId, String shortCode,
                           String resultLabel, ResultLevel level, String category,
                           Boolean nonStandaloneAncillaryResult, UUID autoPopulateBooleanResult,
                           List<TemplatePrompt> prompts) {

    /**
     * Copies the lists.
     *
     * @param lineId                       the template-local line id
     * @param childLineIds                 the child line ids
     * @param resultDefinitionId           the result definition
     * @param shortCode                    the short code
     * @param resultLabel                  the label
     * @param level                        the level
     * @param category                     the category
     * @param nonStandaloneAncillaryResult the flag; null when absent
     * @param autoPopulateBooleanResult    a result definition id; null when absent
     * @param prompts                      the prompts
     */
    public TemplateLine {
        childLineIds = childLineIds == null ? List.of() : List.copyOf(childLineIds);
        prompts = prompts == null ? List.of() : List.copyOf(prompts);
    }
}

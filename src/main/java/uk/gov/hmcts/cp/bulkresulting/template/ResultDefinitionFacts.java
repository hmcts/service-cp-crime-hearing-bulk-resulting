package uk.gov.hmcts.cp.bulkresulting.template;

import java.util.List;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;

/**
 * What the template checks read of one result definition valid on the hearing date (003 consumed
 * read 6).
 *
 * @param id                  the result definition id
 * @param shortCode           its short code
 * @param label               its label
 * @param level               its level (reference data's C, D or O)
 * @param category            its category
 * @param financial           reference data's {@code financial} as sent, {@code Y} (case ignored)
 *                            meaning financial; null when absent
 * @param groups              its {@code resultDefinitionGroup} values, split on commas and trimmed, in
 *                            order; empty when absent
 * @param excludedFromResults whether it is excluded from results; absent is false
 */
public record ResultDefinitionFacts(UUID id, String shortCode, String label, ResultLevel level, String category,
                                    String financial, List<String> groups, boolean excludedFromResults) {

    /**
     * Copies the groups.
     *
     * @param id                  the result definition id
     * @param shortCode           the short code
     * @param label               the label
     * @param level               the level
     * @param category            the category
     * @param financial           the financial flag as sent; null when absent
     * @param groups              the groups
     * @param excludedFromResults whether it is excluded from results
     */
    public ResultDefinitionFacts {
        groups = List.copyOf(groups);
    }
}

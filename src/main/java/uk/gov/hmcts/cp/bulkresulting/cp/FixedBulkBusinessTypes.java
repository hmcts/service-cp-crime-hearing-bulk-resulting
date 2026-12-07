package uk.gov.hmcts.cp.bulkresulting.cp;

import java.util.Set;
import uk.gov.hmcts.cp.bulkresulting.search.BusinessType;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;

/**
 * The fixed bulk business types, {@code ENF} and {@code ENF_AUTO}: the behaviour on {@code main}
 * until reference data marks bulk business types itself (User Story 5), when this adapter is deleted.
 */
public class FixedBulkBusinessTypes implements BulkBusinessTypes {

    private static final Set<String> TYPES = Set.of(BusinessType.ENF.getValue(), BusinessType.ENF_AUTO.getValue());

    @Override
    public Set<String> current(final CallerContext caller) {
        return TYPES;
    }
}

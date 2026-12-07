package uk.gov.hmcts.cp.bulkresulting.search.port;

import java.util.Set;

/** The bulk business types: the rota business type codes a bulk search may cover. */
public interface BulkBusinessTypes {

    /**
     * The current bulk business types.
     *
     * @param caller the calling user
     * @return the codes, for example {@code ENF} and {@code ENF_AUTO}
     */
    Set<String> current(CallerContext caller);
}

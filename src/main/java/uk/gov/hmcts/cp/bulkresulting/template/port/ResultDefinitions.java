package uk.gov.hmcts.cp.bulkresulting.template.port;

import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.template.ResultDefinitionFacts;

/**
 * The result definitions valid on a date, by id, from reference data as the submitter (003 template
 * read 1, consumed read 6).
 */
public interface ResultDefinitions {

    /**
     * Reads the definitions valid on a date.
     *
     * @param on     the hearing date
     * @param ids    the template's result definition ids
     * @param caller the submitter
     * @return the definitions by id; an id with no definition on the date is absent
     * @throws CpDependencyException when no usable answer arrives
     */
    Map<UUID, ResultDefinitionFacts> validOn(LocalDate on, Set<UUID> ids, CallerContext caller);
}

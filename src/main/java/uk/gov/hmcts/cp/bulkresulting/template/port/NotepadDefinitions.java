package uk.gov.hmcts.cp.bulkresulting.template.port;

import java.time.LocalDate;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.template.NotepadDefinition;

/**
 * Reference data's notepad definition of a short code on a date, the answer the hearing user
 * interface builds its result form from, read as the submitter (003 template read 2, consumed read 7).
 */
public interface NotepadDefinitions {

    /**
     * Reads one notepad definition.
     *
     * @param shortCode the result definition's short code, sent as {@code originalText}
     * @param on        the hearing date, sent as {@code orderedDate}
     * @param caller    the submitter
     * @return the definition; one that names no result definition when reference data could not
     *         resolve the short code on the date
     * @throws CpDependencyException when no usable answer arrives
     */
    NotepadDefinition definition(String shortCode, LocalDate on, CallerContext caller);
}

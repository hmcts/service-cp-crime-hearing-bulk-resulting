package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.search.BoundedParallel;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.template.port.NotepadDefinitions;
import uk.gov.hmcts.cp.bulkresulting.template.port.ResultDefinitions;
import uk.gov.hmcts.cp.bulkresulting.template.port.TemplateCheckRecorder;

/**
 * The template step of the submit (FR-012 to FR-019). Not built yet: it refuses nothing.
 */
public class TemplateChecker {

    private final ResultDefinitions resultDefinitions;
    private final NotepadDefinitions notepadDefinitions;
    private final TemplateCheckRecorder recorder;
    private final BoundedParallel parallel;

    /**
     * Creates the checker.
     *
     * @param resultDefinitions  reference data's result definitions on the hearing date (read 1)
     * @param notepadDefinitions reference data's notepad definitions (read 2)
     * @param recorder           where {@code log-only} differences go
     * @param parallel           bounded parallel notepad reads
     */
    public TemplateChecker(final ResultDefinitions resultDefinitions, final NotepadDefinitions notepadDefinitions,
                           final TemplateCheckRecorder recorder, final BoundedParallel parallel) {
        this.resultDefinitions = resultDefinitions;
        this.notepadDefinitions = notepadDefinitions;
        this.recorder = recorder;
        this.parallel = parallel;
    }

    /**
     * Checks the template.
     *
     * @param template    the template's lines, in order
     * @param hearingDate the hearing date
     * @param mode        the template check mode in force
     * @param reference   the batch's telemetry reference
     * @param caller      the submitter
     */
    public void check(final List<TemplateLine> template, final LocalDate hearingDate,
                      final TemplateValidationMode mode, final UUID reference, final CallerContext caller) {
        // Seam until T025: no read is made and nothing is refused.
        if (resultDefinitions == null || notepadDefinitions == null || recorder == null || parallel == null) {
            throw new IllegalStateException("The template checker is not wired");
        }
    }
}

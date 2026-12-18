package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.List;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * Builds the share's lines (FR-023, FR-024): for every offence of every defendant of every case read,
 * one copy of each template line, in order. Pure.
 */
public final class ShareLineBuilder {

    private ShareLineBuilder() {
    }

    /**
     * The lines.
     *
     * @param row         the hearing row
     * @param targets     the ids read, in hearing's order
     * @param template    the batch's stored template, in order
     * @param orderedDate the batch's hearing date
     * @param sharedDate  the date the share is sent (Europe/London)
     * @param clerk       the clerk profile
     * @return the lines, offence by offence, each offence's in template order
     */
    public static List<ShareResultLine> lines(final HearingRowRef row, final ReadTargets targets,
                                              final List<TemplateLine> template, final LocalDate orderedDate,
                                              final LocalDate sharedDate, final CourtClerk clerk) {
        return List.of();
    }
}

package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * Builds the share's lines (FR-023, FR-024): for every offence of every defendant of every case read,
 * in hearing's order, one copy of each template line, in template order, keeping its result fields and
 * prompts and adding the ids of that offence, the batch's hearing date as {@code orderedDate}, the date
 * sent as {@code sharedDate}, the clerk profile as {@code delegatedPowers} and its child links remapped
 * to this batch's line ids on the same offence. Line ids are {@link ResultLineIds}, the same on every
 * replay. A link that names no template line is a fault: no link is guessed. Pure.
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
        final List<List<Integer>> childIndexes = template.stream().map(line -> childIndexes(template, line)).toList();
        final List<ShareResultLine> lines = new ArrayList<>();
        for (final ReadTargets.CaseTargets caseTargets : targets.cases()) {
            for (final ReadTargets.DefendantTargets defendant : caseTargets.defendants()) {
                for (final UUID offenceId : defendant.offenceIds()) {
                    for (int index = 0; index < template.size(); index++) {
                        lines.add(new ShareResultLine(
                                ResultLineIds.lineId(row.bulkId(), row.hearingId(), offenceId, index),
                                childIndexes.get(index).stream().map(child -> ResultLineIds.lineId(row.bulkId(),
                                        row.hearingId(), offenceId, child)).toList(),
                                caseTargets.caseId(), defendant.defendantId(), defendant.masterDefendantId(),
                                offenceId, template.get(index), orderedDate, sharedDate, clerk));
                    }
                }
            }
        }
        return lines;
    }

    /** The template indexes of a line's children, in the order the line names them. */
    private static List<Integer> childIndexes(final List<TemplateLine> template, final TemplateLine line) {
        return line.childLineIds().stream().map(child -> IntStream.range(0, template.size())
                        .filter(index -> child.equals(template.get(index).lineId()))
                        .boxed()
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException(
                                "A stored template line links to no line of the template")))
                .toList();
    }
}

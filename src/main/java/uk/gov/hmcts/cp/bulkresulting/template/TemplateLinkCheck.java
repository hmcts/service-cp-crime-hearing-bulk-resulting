package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * 003's {@code TEMPLATE_LINK} check (003 FR-015; 003 plan, template checks): the template's line ids
 * are unique, every child link names a line of the template, a line has at most one parent and no
 * line is its own ancestor. A pure function over the lines, used by 004's template pass on the stored
 * template (004 FR-026a) through {@link #intact}, and by 003's submit checks through
 * {@link #problems}, which names each broken link. No link is guessed. A line with no id cannot be
 * linked to, so it is judged only by its own links.
 */
public final class TemplateLinkCheck {

    private static final String LINE_ID = "lineId";

    private TemplateLinkCheck() {
    }

    /** A child link: the line declaring it, its position in that line's {@code childLineIds}, and the child. */
    private record Link(int lineIndex, int position, UUID child) {
    }

    /**
     * The template's broken links, each named by the line index and field it concerns: a repeated line
     * id on the repeat's {@code lineId}; a link to no line, and a line's second parent, on that link's
     * {@code childLineIds[n]}; a cycle once, on the link from its first line in template order to the
     * next line of the cycle.
     *
     * @param lines       the template's lines, in order
     * @param hearingDate the hearing date the template is checked for
     * @return the problems, in line order; empty exactly when {@link #intact} is true
     */
    public static List<TemplateProblem> problems(final List<TemplateLine> lines, final LocalDate hearingDate) {
        final List<TemplateProblem> problems = new ArrayList<>();
        final Map<UUID, Integer> firstIndex = new HashMap<>();
        for (int index = 0; index < lines.size(); index++) {
            final UUID lineId = lines.get(index).lineId();
            if (lineId != null && firstIndex.putIfAbsent(lineId, index) != null) {
                problems.add(problem(index, LINE_ID, lineId, hearingDate));
            }
        }
        final Map<UUID, Link> parentLinks = new HashMap<>();
        for (int index = 0; index < lines.size(); index++) {
            final List<UUID> children = lines.get(index).childLineIds();
            for (int position = 0; position < children.size(); position++) {
                final UUID child = children.get(position);
                if (firstIndex.containsKey(child) && !parentLinks.containsKey(child)) {
                    parentLinks.put(child, link(index, position, child));
                } else {
                    problems.add(problem(index, childField(position), child, hearingDate));
                }
            }
        }
        cycles(lines, parentLinks).forEach(link ->
                problems.add(problem(link.lineIndex(), childField(link.position()), link.child(), hearingDate)));
        problems.sort(Comparator.comparingInt(TemplateProblem::lineIndex));
        return List.copyOf(problems);
    }

    /**
     * Judges the template's links.
     *
     * @param lines the template's lines, in order
     * @return true when every link holds
     */
    public static boolean intact(final List<TemplateLine> lines) {
        return problems(lines, null).isEmpty();
    }

    /**
     * One link per cycle: with at most one parent per line, a cycle is a walk up the parents that comes
     * back to the line it started from; each is named once, from its first line in template order.
     */
    private static List<Link> cycles(final List<TemplateLine> lines, final Map<UUID, Link> parentLinks) {
        final List<Link> cycles = new ArrayList<>();
        final Set<UUID> inCycle = new HashSet<>();
        final Set<UUID> seen = new HashSet<>();
        for (final TemplateLine line : lines) {
            final UUID start = line.lineId();
            if (start != null && !inCycle.contains(start)) {
                seen.clear();
                UUID node = start;
                UUID parent = parentOf(lines, parentLinks, node);
                while (parent != null && !parent.equals(start) && seen.add(parent)) {
                    node = parent;
                    parent = parentOf(lines, parentLinks, node);
                }
                if (start.equals(parent)) {
                    cycles.add(parentLinks.get(node));
                    inCycle.add(start);
                    inCycle.addAll(seen);
                }
            }
        }
        return cycles;
    }

    private static Link link(final int lineIndex, final int position, final UUID child) {
        return new Link(lineIndex, position, child);
    }

    private static UUID parentOf(final List<TemplateLine> lines, final Map<UUID, Link> parentLinks, final UUID child) {
        final Link link = parentLinks.get(child);
        return link == null ? null : lines.get(link.lineIndex()).lineId();
    }

    private static String childField(final int position) {
        return "childLineIds[" + position + "]";
    }

    private static TemplateProblem problem(final int lineIndex, final String field, final UUID sent,
                                           final LocalDate hearingDate) {
        return new TemplateProblem(lineIndex, TemplateCheck.TEMPLATE_LINK, field, null,
                sent == null ? null : sent.toString(), hearingDate);
    }
}

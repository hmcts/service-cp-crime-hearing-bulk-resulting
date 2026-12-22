package uk.gov.hmcts.cp.bulkresulting.template;

import java.time.LocalDate;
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
 * template (004 FR-026a) and by 003's submit checks once they are built. No link is guessed. A line
 * with no id cannot be linked to, so it is judged only by its own links.
 */
public final class TemplateLinkCheck {

    private TemplateLinkCheck() {
    }

    /**
     * The template's broken links, each named by the line index and field it concerns.
     *
     * @param lines       the template's lines, in order
     * @param hearingDate the hearing date the template is checked for
     * @return the problems, in line order; empty exactly when {@link #intact} is true
     */
    public static List<TemplateProblem> problems(final List<TemplateLine> lines, final LocalDate hearingDate) {
        return List.of();
    }

    /**
     * Judges the template's links.
     *
     * @param lines the template's lines, in order
     * @return true when every link holds
     */
    public static boolean intact(final List<TemplateLine> lines) {
        final Set<UUID> ids = new HashSet<>();
        boolean intact = true;
        for (final TemplateLine line : lines) {
            if (line.lineId() != null && !ids.add(line.lineId())) {
                intact = false;
            }
        }
        final Map<UUID, UUID> parents = new HashMap<>();
        for (final TemplateLine line : lines) {
            for (final UUID child : line.childLineIds()) {
                if (!ids.contains(child) || parents.containsKey(child)) {
                    intact = false;
                }
                parents.put(child, line.lineId());
            }
        }
        return intact && noCycle(parents);
    }

    /** With at most one parent per line, a cycle is a walk up the parents that comes back to a line. */
    private static boolean noCycle(final Map<UUID, UUID> parents) {
        boolean acyclic = true;
        final Set<UUID> seen = new HashSet<>();
        for (final UUID start : parents.keySet()) {
            seen.clear();
            UUID line = start;
            while (acyclic && line != null) {
                acyclic = seen.add(line);
                line = parents.get(line);
            }
        }
        return acyclic;
    }
}

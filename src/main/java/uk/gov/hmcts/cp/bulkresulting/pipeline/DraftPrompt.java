package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.util.List;
import java.util.UUID;

/**
 * One prompt of a draft line, in the typed form the hearing user interface writes (contracts/
 * consumed-apis.md, Draft prompts): a single prompt, or the parts of a name and address grouped under
 * one prompt. Its text form carries no label or value.
 */
public sealed interface DraftPrompt permits DraftPrompt.Single, DraftPrompt.Group {

    /**
     * A single prompt, or one part of a group.
     *
     * @param type       {@code HIDDEN} for a hidden prompt choice, else its component type, else its type
     *                   ({@code TXT} for a part)
     * @param label      the template prompt's label
     * @param value      the template prompt's value, as the template holds it
     * @param welshValue the template prompt's Welsh value; null when absent
     * @param promptId   the template prompt's id; null when absent
     * @param promptRef  the template prompt's reference
     */
    record Single(String type, String label, String value, String welshValue, UUID promptId, String promptRef)
            implements DraftPrompt {

        @Override
        public String toString() {
            return "Single[type=" + type + ", promptRef=" + promptRef + "]";
        }
    }

    /**
     * The parts of a name and address, at the first part's place.
     *
     * @param type      the prompt choice's type ({@code NAMEADDRESS} or {@code ADDRESS}); a hidden choice is
     *                  never grouped (its line is undraftable)
     * @param label     the prompt choice's label
     * @param parts     the parts, in template order
     * @param promptId  the prompt choice's code
     * @param promptRef the prompt choice's reference
     */
    record Group(String type, String label, List<Single> parts, UUID promptId, String promptRef)
            implements DraftPrompt {

        /**
         * Copies the list.
         *
         * @param type      the type
         * @param label     the label
         * @param parts     the parts
         * @param promptId  the prompt choice's code
         * @param promptRef the prompt choice's reference
         */
        public Group {
            parts = List.copyOf(parts);
        }

        @Override
        public String toString() {
            return "Group[type=" + type + ", promptRef=" + promptRef + ", parts=" + parts.size() + "]";
        }
    }
}

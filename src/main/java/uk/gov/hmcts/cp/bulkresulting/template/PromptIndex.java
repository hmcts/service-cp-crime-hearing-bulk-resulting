package uk.gov.hmcts.cp.bulkresulting.template;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Finds the prompt choice, or the part or child of one, that a template prompt's {@code id} names, as
 * the hearing user interface sends prompts: a name and address ({@code NAMEADDRESS} or {@code ADDRESS}
 * with parts) arrives only as its parts, each as its own prompt; a one-of ({@code ONEOF}) arrives only
 * as its chosen child; every other choice, a duration included, arrives whole under its own code.
 * Codes are compared case ignored. Shared by {@link PromptCheck} and {@link PromptValueCheck}.
 */
final class PromptIndex {

    private static final Set<String> ADDRESS_TYPES = Set.of("NAMEADDRESS", "ADDRESS");
    private static final String ONE_OF = "ONEOF";

    private PromptIndex() {
    }

    /** How a template prompt relates to its prompt choice. */
    /* default */ enum Kind {
        /** The choice itself. */
        CHOICE,
        /** A part of a name and address. */
        ADDRESS_PART,
        /** The chosen child of a one-of. */
        ONE_OF_CHILD
    }

    /**
     * What a template prompt names.
     *
     * @param choice the prompt choice
     * @param part   the part or child named; null when the prompt is the choice itself
     * @param kind   how the prompt relates to the choice
     */
    /* default */ record Resolved(NotepadDefinition.PromptChoice choice, NotepadDefinition.PromptPart part, Kind kind) {

        /**
         * The reference the prompt must carry.
         *
         * @return the part's reference, or the choice's
         */
        /* default */ String promptRef() {
            return part == null ? choice.promptRef() : part.promptRef();
        }

        /**
         * The label the prompt must carry.
         *
         * @return the part's label, or the choice's
         */
        /* default */ String label() {
            return part == null ? choice.label() : part.label();
        }
    }

    /**
     * Whether a choice is a name and address whose parts arrive as their own prompts.
     *
     * @param choice the choice
     * @return true for a {@code NAMEADDRESS} or {@code ADDRESS} choice with parts; false for a choice
     *         with no type
     */
    /* default */ static boolean isAddress(final NotepadDefinition.PromptChoice choice) {
        return choice.type() != null && ADDRESS_TYPES.contains(choice.type()) && !choice.children().isEmpty();
    }

    /**
     * Whether a choice is a one-of, arriving only as its chosen child.
     *
     * @param choice the choice
     * @return true for a {@code ONEOF} choice
     */
    /* default */ static boolean isOneOf(final NotepadDefinition.PromptChoice choice) {
        return ONE_OF.equals(choice.type());
    }

    /**
     * The key a prompt id or code is compared by.
     *
     * @param code a code or id as text; may be null
     * @return the code in lower case; null for null
     */
    /* default */ static String key(final String code) {
        return code == null ? null : code.toLowerCase(Locale.ROOT);
    }

    /**
     * What the prompt id names in the definition.
     *
     * @param notepad the line's notepad definition
     * @param id      the prompt's id
     * @return the choice, part or child named; empty when it names none the user interface sends
     */
    /* default */ static Optional<Resolved> resolve(final NotepadDefinition notepad, final UUID id) {
        Optional<Resolved> resolved = Optional.empty();
        if (id != null) {
            final String key = id.toString();
            for (final NotepadDefinition.PromptChoice choice : notepad.promptChoices()) {
                if (resolved.isEmpty()) {
                    resolved = resolve(choice, key);
                }
            }
        }
        return resolved;
    }

    private static Optional<Resolved> resolve(final NotepadDefinition.PromptChoice choice, final String key) {
        final Optional<Resolved> resolved;
        if (isAddress(choice) || isOneOf(choice)) {
            final Kind kind = isAddress(choice) ? Kind.ADDRESS_PART : Kind.ONE_OF_CHILD;
            resolved = choice.children().stream()
                    .filter(part -> key.equalsIgnoreCase(part.code()))
                    .findFirst()
                    .map(part -> new Resolved(choice, part, kind));
        } else if (key.equalsIgnoreCase(choice.code())) {
            resolved = Optional.of(new Resolved(choice, null, Kind.CHOICE));
        } else {
            resolved = Optional.empty();
        }
        return resolved;
    }
}

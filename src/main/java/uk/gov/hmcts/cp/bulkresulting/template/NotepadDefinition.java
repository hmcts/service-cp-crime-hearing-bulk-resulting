package uk.gov.hmcts.cp.bulkresulting.template;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * What the template checks read of reference data's notepad definition of a short code on the
 * hearing date (003 consumed read 7). Fields absent from the answer are null, false or empty.
 *
 * @param resultDefinitionId           the result definition; null when reference data names none (it
 *                                     could not resolve the short code on the date)
 * @param nonStandaloneAncillaryResult the flag; absent is false
 * @param autoPopulateBooleanResult    a result definition id; null when absent
 * @param conditionalMandatory         whether the definition relaxes its parent's mandatory child rule
 * @param excludedFromResults          whether it is excluded from results
 * @param promptChoices                its prompt choices, in reference data's order
 * @param childResultDefinitions       the result definitions allowed as its children
 */
public record NotepadDefinition(UUID resultDefinitionId, boolean nonStandaloneAncillaryResult,
                                UUID autoPopulateBooleanResult, boolean conditionalMandatory,
                                boolean excludedFromResults, List<PromptChoice> promptChoices,
                                List<ChildDefinition> childResultDefinitions) {

    /**
     * Copies the lists.
     *
     * @param resultDefinitionId           the result definition; null when none
     * @param nonStandaloneAncillaryResult the flag
     * @param autoPopulateBooleanResult    a result definition id; null when absent
     * @param conditionalMandatory         the flag
     * @param excludedFromResults          the flag
     * @param promptChoices                the prompt choices
     * @param childResultDefinitions       the child result definitions
     */
    public NotepadDefinition {
        promptChoices = List.copyOf(promptChoices);
        childResultDefinitions = List.copyOf(childResultDefinitions);
    }

    /**
     * A definition that names no result definition.
     *
     * @return the definition
     */
    public static NotepadDefinition none() {
        return new NotepadDefinition(null, false, null, false, false, List.of(), List.of());
    }

    /**
     * One prompt choice. Bounds are kept as reference data sends them, a number as its text; null when
     * absent.
     *
     * @param code             the prompt's code, the id the hearing user interface sends
     * @param promptRef        its reference
     * @param label            its label
     * @param type             its hearing user interface prompt type: reference data's {@code componentType}
     *                         when sent (for example {@code HCROOM}, {@code ONEOF}), else its {@code type}
     * @param hidden           whether it is hidden
     * @param required         whether it is required
     * @param multipleAllowed  whether it may repeat
     * @param fixedList        its fixed list values, in order
     * @param minLength        its minimum length
     * @param maxLength        its maximum length
     * @param minValue         its minimum value
     * @param maxValue         its maximum value
     * @param futureDate       whether a date must be after the hearing date
     * @param durationSequence its duration sequence; null when absent
     * @param children         its parts: a duration's units, or an address's parts
     */
    public record PromptChoice(String code, String promptRef, String label, String type, boolean hidden,
                               boolean required, boolean multipleAllowed, List<String> fixedList, String minLength,
                               String maxLength, String minValue, String maxValue, boolean futureDate,
                               Integer durationSequence, List<PromptPart> children) {

        /**
         * Copies the lists.
         *
         * @param code             the code
         * @param promptRef        the reference
         * @param label            the label
         * @param type             the type
         * @param hidden           whether hidden
         * @param required         whether required
         * @param multipleAllowed  whether it may repeat
         * @param fixedList        the fixed list
         * @param minLength        the minimum length
         * @param maxLength        the maximum length
         * @param minValue         the minimum value
         * @param maxValue         the maximum value
         * @param futureDate       whether a future date
         * @param durationSequence the duration sequence
         * @param children         the parts
         */
        public PromptChoice {
            fixedList = List.copyOf(fixedList);
            children = List.copyOf(children);
        }
    }

    /**
     * One part of a prompt choice: a duration's unit, an address's part or a one-of's child. Bounds as in
     * {@link PromptChoice}; a duration unit's {@code minValue} and {@code maxValue} are numeric. Only a
     * one-of's child carries a fixed list, {@code multipleAllowed}, {@code futureDate}, a duration
     * sequence or units of its own; a unit or an address part has none (empty, false or null).
     *
     * @param code             the part's code; null when absent
     * @param promptRef        its reference
     * @param label            its label (a duration's unit)
     * @param type             its type; for a one-of's child, reference data's {@code componentType} when
     *                         sent, else its {@code type}
     * @param partName         its address part name
     * @param required         whether it is required
     * @param minLength        its minimum length
     * @param maxLength        its maximum length
     * @param minValue         its minimum value
     * @param maxValue         its maximum value
     * @param fixedList        a one-of child's fixed list values, in order
     * @param multipleAllowed  whether a one-of child's duration may carry several pairs
     * @param futureDate       whether a one-of child's date must be after the hearing date
     * @param durationSequence a one-of child's duration sequence; null when absent
     * @param children         a one-of child's duration units
     */
    public record PromptPart(String code, String promptRef, String label, String type, String partName,
                             boolean required, String minLength, String maxLength, String minValue,
                             String maxValue, List<String> fixedList, boolean multipleAllowed, boolean futureDate,
                             Integer durationSequence, List<PromptPart> children) {

        /**
         * Copies the lists.
         *
         * @param code             the code
         * @param promptRef        the reference
         * @param label            the label
         * @param type             the type
         * @param partName         the address part name
         * @param required         whether required
         * @param minLength        the minimum length
         * @param maxLength        the maximum length
         * @param minValue         the minimum value
         * @param maxValue         the maximum value
         * @param fixedList        the fixed list
         * @param multipleAllowed  whether it may repeat
         * @param futureDate       whether a future date
         * @param durationSequence the duration sequence
         * @param children         the duration units
         */
        public PromptPart {
            fixedList = List.copyOf(fixedList);
            children = List.copyOf(children);
        }

        /**
         * A duration's unit or an address's part, which carries no fixed list, flags, sequence or units.
         *
         * @param code      the code
         * @param promptRef the reference
         * @param label     the label
         * @param type      the type
         * @param partName  the address part name
         * @param required  whether required
         * @param minLength the minimum length
         * @param maxLength the maximum length
         * @param minValue  the minimum value
         * @param maxValue  the maximum value
         */
        public PromptPart(final String code, final String promptRef, final String label, final String type,
                          final String partName, final boolean required, final String minLength,
                          final String maxLength, final String minValue, final String maxValue) {
            this(code, promptRef, label, type, partName, required, minLength, maxLength, minValue, maxValue,
                    List.of(), false, false, null, List.of());
        }

        /**
         * The part under another reference, everything else kept.
         *
         * @param reference the reference
         * @return the part
         */
        public PromptPart withPromptRef(final String reference) {
            return new PromptPart(code, reference, label, type, partName, required, minLength, maxLength, minValue,
                    maxValue, fixedList, multipleAllowed, futureDate, durationSequence, children);
        }
    }

    /**
     * A result definition allowed as a child. No check reads {@code childResultCodes} today: a
     * {@code oneOf} or {@code atleastOneOf} rule is met only by a listed child's own {@code code}
     * ({@link StructureCheck}). It is kept on purpose, parsed as reference data sends it, so that the
     * parity gate (T026) can show whether reference data relies on it; if it does not, it is dropped
     * from this record and from the notepad parse.
     *
     * @param code                the child's result definition id, as reference data sends it
     * @param shortCode           its short code; null when absent
     * @param ruleType            its rule
     * @param childResultCodes    the codes its own rule lists
     * @param excludedFromResults whether it is excluded from results
     */
    public record ChildDefinition(String code, String shortCode, RuleType ruleType, List<String> childResultCodes,
                                  boolean excludedFromResults) {

        /**
         * Copies the codes.
         *
         * @param code                the code
         * @param shortCode           the short code
         * @param ruleType            the rule
         * @param childResultCodes    the codes
         * @param excludedFromResults the flag
         */
        public ChildDefinition {
            childResultCodes = List.copyOf(childResultCodes);
        }
    }

    /** A child result definition's rule, as the hearing user interface applies it. */
    public enum RuleType {
        /** The child must be present, unless the parent is conditionally mandatory. */
        MANDATORY("mandatory"),
        /** The child may be present. */
        OPTIONAL("optional"),
        /** One of the listed children must be present. */
        ONE_OF("oneOf"),
        /** At least one of the listed children must be present. */
        ATLEAST_ONE_OF("atleastOneOf");

        private final String wireValue;

        RuleType(final String wireValue) {
            this.wireValue = wireValue;
        }

        /**
         * The wire value.
         *
         * @return the value reference data sends
         */
        public String value() {
            return wireValue;
        }

        /**
         * Parses a wire value, case sensitive.
         *
         * @param value the value
         * @return the rule
         * @throws IllegalArgumentException for any other value
         */
        public static RuleType fromValue(final String value) {
            return Arrays.stream(values()).filter(rule -> rule.wireValue.equals(value)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown rule type"));
        }
    }
}

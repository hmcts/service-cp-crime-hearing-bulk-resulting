package uk.gov.hmcts.cp.bulkresulting.template;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;

/**
 * The {@code PROMPT_VALUE} check (FR-015; plan, template checks, the type table): each prompt's value
 * is valid for its prompt type, as the hearing user interface serialises it, within the prompt's
 * bounds and fixed list, and a future-date prompt's date is after the hearing date. One validator per
 * type; a type not in the table, or no type, is not value-checked, and a prompt of a hidden choice (a part or
 * one-of child of one included) is taken as sent. A one-of's child is judged by its own type, fixed list,
 * units and future date as the notepad answer gives them. A
 * {@code welshValue}, checked only where the prompt has one, is judged as the value is for the free
 * text types and taken as sent for the others. A prompt the definition does not hold is left to
 * {@link PromptCheck}. Bounds are read as numbers; a bound that is not one does not limit. Pure.
 */
public final class PromptValueCheck {

    private static final String TEXT_TYPE = "TXT";
    private static final String MULTIPLE_SEPARATOR = "###";
    private static final int SEQUENCE_LIMITED = 2;
    private static final BigDecimal SEQUENCE_LIMIT = BigDecimal.valueOf(1_000);
    private static final Pattern NUMBER = Pattern.compile("-?\\d+(\\.\\d+)?");
    private static final Pattern INTEGER_FORM = Pattern.compile("-?\\d+");
    private static final Pattern CURRENCY_FORM = Pattern.compile("-?\\d+\\.\\d{2}");
    private static final Pattern DATE_FORM = Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2})");
    private static final Pattern TIME_FORM = Pattern.compile("([01]?\\d|2[0-3]):[0-5]\\d");
    private static final Pattern DURATION_AMOUNT = Pattern.compile("(\\d+) ");
    private static final Set<String> FREE_TEXT = Set.of(TEXT_TYPE, "HCROOM");
    private static final Map<String, Validator> VALIDATORS = Map.ofEntries(
            Map.entry(TEXT_TYPE, (value, spec, hearingDate) -> text(value, spec)),
            Map.entry("HCROOM", (value, spec, hearingDate) -> text(value, spec)),
            Map.entry("INT", (value, spec, hearingDate) -> integer(value, spec)),
            Map.entry("INTM", (value, spec, hearingDate) -> integer(value, spec)),
            Map.entry("CURR", (value, spec, hearingDate) -> currency(value, spec)),
            Map.entry("DATE", PromptValueCheck::date),
            Map.entry("TIME", (value, spec, hearingDate) -> TIME_FORM.matcher(value).matches()),
            Map.entry("BOOLEAN", (value, spec, hearingDate) -> bool(value)),
            Map.entry("YESBOX", (value, spec, hearingDate) -> bool(value)),
            Map.entry("DURATION", (value, spec, hearingDate) -> duration(value, spec)),
            Map.entry("FIXL", (value, spec, hearingDate) -> spec.fixedList().contains(value)),
            Map.entry("FIXLO", (value, spec, hearingDate) -> !value.isEmpty()),
            Map.entry("FIXLM", (value, spec, hearingDate) -> fixedListMultiple(value, spec)),
            Map.entry("FIXLOM", (value, spec, hearingDate) -> allNonEmpty(selections(value))),
            Map.entry("HIDDEN", (value, spec, hearingDate) -> true));

    private PromptValueCheck() {
    }

    /** One prompt type's validator. */
    @FunctionalInterface
    private interface Validator {
        boolean accepts(String value, Spec spec, LocalDate hearingDate);
    }

    /**
     * What a value is judged against.
     *
     * @param type             the type named in a problem's {@code expected}
     * @param validatorType    the type whose validator judges it
     * @param minLength        the minimum length
     * @param maxLength        the maximum length
     * @param minValue         the minimum value
     * @param maxValue         the maximum value
     * @param fixedList        the fixed list
     * @param multipleAllowed  whether a duration may carry several pairs
     * @param futureDate       whether a date must be after the hearing date
     * @param durationSequence the duration sequence; null when absent
     * @param units            a duration's units
     */
    private record Spec(String type, String validatorType, String minLength, String maxLength, String minValue,
                        String maxValue, List<String> fixedList, boolean multipleAllowed, boolean futureDate,
                        Integer durationSequence, List<NotepadDefinition.PromptPart> units) {
    }

    /**
     * The line's prompt value problems.
     *
     * @param lineIndex   the line's index in the template
     * @param line        the line
     * @param notepad     its notepad definition, the line's own ({@link LineFieldCheck#comparable})
     * @param hearingDate the hearing date
     * @return the problems, in prompt order; empty when every value is valid
     */
    public static List<TemplateProblem> problems(final int lineIndex, final TemplateLine line,
                                                 final NotepadDefinition notepad, final LocalDate hearingDate) {
        final List<TemplateProblem> problems = new ArrayList<>();
        for (int index = 0; index < line.prompts().size(); index++) {
            final TemplatePrompt prompt = line.prompts().get(index);
            final Optional<Spec> spec = PromptIndex.resolve(notepad, prompt).flatMap(PromptValueCheck::spec);
            if (spec.isPresent() && validated(spec.get().validatorType())) {
                final Spec judged = spec.get();
                final Validator validator = VALIDATORS.get(judged.validatorType());
                final String field = "prompts[" + index + "]";
                if (!accepts(validator, prompt.value(), judged, hearingDate)) {
                    problems.add(new TemplateProblem(lineIndex, TemplateCheck.PROMPT_VALUE, field + ".value",
                            judged.type(), prompt.value(), hearingDate));
                }
                if (prompt.welshValue() != null && FREE_TEXT.contains(judged.validatorType())
                        && !accepts(validator, prompt.welshValue(), judged, hearingDate)) {
                    problems.add(new TemplateProblem(lineIndex, TemplateCheck.PROMPT_VALUE, field + ".welshValue",
                            judged.type(), prompt.welshValue(), hearingDate));
                }
            }
        }
        return List.copyOf(problems);
    }

    /** Whether the type has a validator; a choice or child with no type has none, so is taken as sent. */
    private static boolean validated(final String type) {
        return type != null && VALIDATORS.containsKey(type);
    }

    /** No value is judged as an empty one, which every validator but the hidden prompt's refuses. */
    private static boolean accepts(final Validator validator, final String value, final Spec spec,
                                   final LocalDate hearingDate) {
        return validator.accepts(value == null ? "" : value, spec, hearingDate);
    }

    /**
     * What the prompt is judged against: an address part as text by its own lengths; a one-of's child by
     * its own type, bounds, fixed list, {@code multipleAllowed}, {@code futureDate}, duration sequence and
     * units; any other choice by its own. Empty for a prompt of a hidden choice, a part or child of one
     * included, taken as sent.
     */
    private static Optional<Spec> spec(final PromptIndex.Resolved resolved) {
        final NotepadDefinition.PromptChoice choice = resolved.choice();
        final NotepadDefinition.PromptPart part = resolved.part();
        final Optional<Spec> spec;
        if (choice.hidden()) {
            spec = Optional.empty();
        } else {
            spec = Optional.of(switch (resolved.kind()) {
                case ADDRESS_PART -> new Spec(choice.type(), TEXT_TYPE, part.minLength(), part.maxLength(), null, null,
                        List.of(), false, false, null, List.of());
                case ONE_OF_CHILD -> new Spec(part.type(), part.type(), part.minLength(), part.maxLength(),
                        part.minValue(), part.maxValue(), part.fixedList(), part.multipleAllowed(), part.futureDate(),
                        part.durationSequence(), part.children());
                case CHOICE -> new Spec(choice.type(), choice.type(), choice.minLength(), choice.maxLength(),
                        choice.minValue(), choice.maxValue(), choice.fixedList(), choice.multipleAllowed(),
                        choice.futureDate(), choice.durationSequence(), choice.children());
            });
        }
        return spec;
    }

    private static boolean text(final String value, final Spec spec) {
        return !value.isEmpty() && within(BigDecimal.valueOf(value.length()), spec.minLength(), spec.maxLength());
    }

    private static boolean integer(final String value, final Spec spec) {
        return INTEGER_FORM.matcher(value).matches() && within(new BigDecimal(value), spec.minValue(), spec.maxValue());
    }

    private static boolean currency(final String value, final Spec spec) {
        return CURRENCY_FORM.matcher(value).matches() && within(new BigDecimal(value), spec.minValue(), spec.maxValue());
    }

    private static boolean bool(final String value) {
        return "true".equals(value) || "false".equals(value);
    }

    /** An ISO date that exists; when a future date, after the hearing date. */
    private static boolean date(final String value, final Spec spec, final LocalDate hearingDate) {
        final Matcher matcher = DATE_FORM.matcher(value);
        boolean valid = false;
        if (matcher.matches()) {
            final int year = Integer.parseInt(matcher.group(1));
            final int month = Integer.parseInt(matcher.group(2));
            final int day = Integer.parseInt(matcher.group(3));
            valid = month >= 1 && month <= 12 && day >= 1 && day <= YearMonth.of(year, month).lengthOfMonth()
                    && (!spec.futureDate() || LocalDate.of(year, month, day).isAfter(hearingDate));
        }
        return valid;
    }

    /**
     * Pairs of a non-negative integer and a unit label, separated by single spaces: one pair unless
     * multiple are allowed; each integer within its unit's bounds and, for duration sequence 2, below
     * 1000.
     */
    private static boolean duration(final String value, final Spec spec) {
        String rest = value;
        int pairs = 0;
        boolean valid = !value.isEmpty();
        while (valid && !rest.isEmpty()) {
            final Matcher amount = DURATION_AMOUNT.matcher(rest);
            final String afterAmount = amount.lookingAt() ? rest.substring(amount.end()) : "";
            final Optional<NotepadDefinition.PromptPart> unit = amount.hasMatch()
                    ? unit(spec.units(), afterAmount) : Optional.empty();
            valid = unit.isPresent() && amountAllowed(amount.group(1), unit.get(), spec);
            if (valid) {
                rest = afterAmount.substring(unit.get().label().length());
                valid = rest.isEmpty() || rest.length() > 1 && rest.charAt(0) == ' ';
                rest = rest.isEmpty() ? rest : rest.substring(1);
                pairs++;
            }
        }
        return valid && (pairs == 1 || spec.multipleAllowed());
    }

    /** The unit, of the longest label, that the text starts with as a whole word. */
    private static Optional<NotepadDefinition.PromptPart> unit(final List<NotepadDefinition.PromptPart> units,
                                                                final String text) {
        return units.stream()
                .filter(unit -> unit.label() != null && !unit.label().isEmpty()
                        && (text.equals(unit.label()) || text.startsWith(unit.label() + " ")))
                .max(Comparator.comparingInt(unit -> unit.label().length()));
    }

    private static boolean amountAllowed(final String digits, final NotepadDefinition.PromptPart unit,
                                         final Spec spec) {
        final BigDecimal amount = new BigDecimal(digits);
        return within(amount, unit.minValue(), unit.maxValue())
                && (spec.durationSequence() == null || spec.durationSequence() != SEQUENCE_LIMITED
                || amount.compareTo(SEQUENCE_LIMIT) < 0);
    }

    /** One or more fixed list values joined by {@code ###}, none repeated. */
    private static boolean fixedListMultiple(final String value, final Spec spec) {
        final List<String> selections = selections(value);
        return allNonEmpty(selections) && spec.fixedList().containsAll(selections)
                && selections.stream().distinct().count() == selections.size();
    }

    private static List<String> selections(final String value) {
        return Arrays.asList(value.split(MULTIPLE_SEPARATOR, -1));
    }

    private static boolean allNonEmpty(final List<String> selections) {
        return selections.stream().noneMatch(String::isEmpty);
    }

    /** Whether the number is within the bounds; a bound that is not a number does not limit. */
    private static boolean within(final BigDecimal number, final String min, final String max) {
        return bound(min).map(bound -> number.compareTo(bound) >= 0).orElse(true)
                && bound(max).map(bound -> number.compareTo(bound) <= 0).orElse(true);
    }

    private static Optional<BigDecimal> bound(final String bound) {
        return bound != null && NUMBER.matcher(bound.trim()).matches()
                ? Optional.of(new BigDecimal(bound.trim())) : Optional.empty();
    }
}

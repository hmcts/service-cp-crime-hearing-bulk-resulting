package uk.gov.hmcts.cp.bulkresulting.template;

import java.util.Arrays;

/** The template check mode in force at submit (FR-016), recorded on every batch. */
public enum TemplateValidationMode {
    /** Differences refuse the submit (the default). */
    ENFORCE("enforce"),
    /** Differences are logged and counted; the submit proceeds. */
    LOG_ONLY("log-only"),
    /** The consistency checks are not run. */
    OFF("off");

    private final String wireValue;

    TemplateValidationMode(final String value) {
        this.wireValue = value;
    }

    /**
     * The value as configured and stored.
     *
     * @return {@code enforce}, {@code log-only} or {@code off}
     */
    public String value() {
        return wireValue;
    }

    /**
     * Parses a configured or stored value exactly; anything else stops start-up.
     *
     * @param value the value
     * @return the mode
     * @throws IllegalArgumentException when the value is not one of the three, spelt exactly
     */
    public static TemplateValidationMode fromValue(final String value) {
        return Arrays.stream(values())
                .filter(mode -> mode.wireValue.equals(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "bulkresulting.template-validation.mode must be enforce, log-only or off"));
    }
}

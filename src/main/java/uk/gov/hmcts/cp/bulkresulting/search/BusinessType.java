package uk.gov.hmcts.cp.bulkresulting.search;

/**
 * The business types a hearing search covers. From contract 0.2.0 the {@code businessType} query
 * parameter is a plain code, so the service owns the set it accepts.
 */
public enum BusinessType {
    ENF("ENF"),
    ENF_AUTO("ENF_AUTO");

    private final String value;

    BusinessType(final String value) {
        this.value = value;
    }

    /**
     * The code as listing and the contract spell it.
     *
     * @return the code
     */
    public String getValue() {
        return value;
    }

    /**
     * Parses a code.
     *
     * @param value the code
     * @return the business type
     * @throws InvalidFilterException when the code is not a business type the search covers
     */
    public static BusinessType fromValue(final String value) {
        for (final BusinessType type : values()) {
            if (type.value.equals(value)) {
                return type;
            }
        }
        throw new InvalidFilterException("businessType is not a bulk business type");
    }
}

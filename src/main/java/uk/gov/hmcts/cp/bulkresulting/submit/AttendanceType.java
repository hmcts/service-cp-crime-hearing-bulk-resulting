package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.Arrays;

/** The one attendance a batch records for every defendant; {@link #NOT_PRESENT} by default. */
public enum AttendanceType {
    /** In person. */
    IN_PERSON,
    /** By video. */
    BY_VIDEO,
    /** Not present: the default when the submission names none. */
    NOT_PRESENT;

    /**
     * Parses a stored or wire value.
     *
     * @param value the value
     * @return the attendance type
     * @throws IllegalArgumentException when the value is not one of the three
     */
    public static AttendanceType fromValue(final String value) {
        return Arrays.stream(values())
                .filter(type -> type.name().equals(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown attendance type"));
    }
}

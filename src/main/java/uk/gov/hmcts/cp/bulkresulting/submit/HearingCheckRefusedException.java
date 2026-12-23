package uk.gov.hmcts.cp.bulkresulting.submit;

import java.io.Serial;
import java.util.List;
import java.util.UUID;

/**
 * A hearing check that refuses the whole submit (400, FR-008, FR-009): {@code HEARING_NOT_FOUND},
 * {@code HEARING_NOT_AT_COURT}, {@code HEARING_NOT_ON_DATE} or {@code HEARING_NOT_BULK_BUSINESS_TYPE},
 * naming every hearing failing it.
 */
public class HearingCheckRefusedException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String code;
    private final List<UUID> hearingIds;

    /**
     * Creates the exception.
     *
     * @param code       the refusal code
     * @param hearingIds every hearing failing the check, in request order
     */
    public HearingCheckRefusedException(final String code, final List<UUID> hearingIds) {
        super("One or more hearings failed " + code);
        this.code = code;
        this.hearingIds = List.copyOf(hearingIds);
    }

    public String getCode() {
        return code;
    }

    public List<UUID> getHearingIds() {
        return hearingIds;
    }
}

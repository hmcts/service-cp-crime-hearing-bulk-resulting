package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.util.UUID;

/**
 * The clerk profile captured at submit (003 FR-024): the share's {@code courtClerk} and every share
 * line's {@code delegatedPowers} (FR-023, FR-031). Personal data: never logged, so its text form
 * names the user id alone.
 *
 * @param userId    the user id
 * @param firstName the first name
 * @param lastName  the last name
 */
public record CourtClerk(UUID userId, String firstName, String lastName) {

    @Override
    public String toString() {
        return "CourtClerk[userId=" + userId + "]";
    }
}

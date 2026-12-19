package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.UUID;

/**
 * The submitter's own profile from usersgroups, kept on the batch as the court clerk (FR-006,
 * FR-024). It is the only personal data the submit stores, and it is never logged.
 *
 * @param userId    the user id
 * @param firstName the first name
 * @param lastName  the last name
 */
public record SubmitterProfile(UUID userId, String firstName, String lastName) {
}

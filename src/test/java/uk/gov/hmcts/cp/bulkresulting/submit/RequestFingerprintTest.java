package uk.gov.hmcts.cp.bulkresulting.submit;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.submit.SubmissionFixtures.COURT;
import static uk.gov.hmcts.cp.bulkresulting.submit.SubmissionFixtures.DAY;
import static uk.gov.hmcts.cp.bulkresulting.submit.SubmissionFixtures.submission;
import static uk.gov.hmcts.cp.bulkresulting.submit.SubmissionFixtures.text;
import static uk.gov.hmcts.cp.bulkresulting.submit.SubmissionFixtures.wdn;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Request fingerprint (FR-003)")
class RequestFingerprintTest {

    private static final UUID H1 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final UUID H2 = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000002");

    @Test
    void fingerprint_of_a_submission_should_be_64_lowercase_hex_characters() {
        assertThat(RequestFingerprint.compute(submission(UUID.randomUUID(), List.of(H1)))).matches("[0-9a-f]{64}");
    }

    @Test
    void fingerprint_should_ignore_the_bulk_id_and_the_order_of_hearing_ids() {
        assertThat(RequestFingerprint.compute(submission(UUID.randomUUID(), List.of(H1, H2))))
                .isEqualTo(RequestFingerprint.compute(submission(UUID.randomUUID(), List.of(H2, H1))));
    }

    @Test
    void fingerprint_should_count_the_order_of_template_lines() {
        final Submission ab = new Submission(UUID.randomUUID(), COURT, DAY, List.of(H1), List.of(wdn(), text("x")),
                AttendanceType.NOT_PRESENT);
        final Submission ba = new Submission(UUID.randomUUID(), COURT, DAY, List.of(H1), List.of(text("x"), wdn()),
                AttendanceType.NOT_PRESENT);

        assertThat(RequestFingerprint.compute(ab)).isNotEqualTo(RequestFingerprint.compute(ba));
    }

    @Test
    void fingerprint_should_change_with_a_hearing_removed_a_prompt_value_or_the_attendance() {
        final String original = RequestFingerprint.compute(new Submission(UUID.randomUUID(), COURT, DAY, List.of(H1, H2),
                List.of(text("x")), AttendanceType.NOT_PRESENT));

        assertThat(RequestFingerprint.compute(new Submission(UUID.randomUUID(), COURT, DAY, List.of(H1),
                List.of(text("x")), AttendanceType.NOT_PRESENT))).isNotEqualTo(original);
        assertThat(RequestFingerprint.compute(new Submission(UUID.randomUUID(), COURT, DAY, List.of(H1, H2),
                List.of(text("y")), AttendanceType.NOT_PRESENT))).isNotEqualTo(original);
        assertThat(RequestFingerprint.compute(new Submission(UUID.randomUUID(), COURT, DAY, List.of(H1, H2),
                List.of(text("x")), AttendanceType.IN_PERSON))).isNotEqualTo(original);
    }

    @Test
    void fingerprint_should_treat_absent_and_empty_lists_alike_and_escape_text() {
        final TemplateLine withNulls = new TemplateLine(wdn().lineId(), null, wdn().resultDefinitionId(), "WDN",
                "Withdrawn", ResultLevel.OFFENCE, "F", null, null, null);
        final Submission absent = new Submission(UUID.randomUUID(), COURT, DAY, List.of(H1), List.of(withNulls),
                AttendanceType.NOT_PRESENT);

        assertThat(RequestFingerprint.compute(absent)).isEqualTo(RequestFingerprint.compute(submission(UUID.randomUUID(),
                List.of(H1))));
        assertThat(RequestFingerprint.compute(new Submission(UUID.randomUUID(), COURT, DAY, List.of(H1),
                List.of(text("a\"b\\c\n\u0001")), AttendanceType.NOT_PRESENT))).matches("[0-9a-f]{64}");
    }
}

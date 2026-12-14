package uk.gov.hmcts.cp.bulkresulting.submit;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Synthetic submissions for the submit tests. */
public final class SubmissionFixtures {

    static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    static final UUID WDN_DEFINITION = UUID.fromString("22222222-2222-4222-8222-222222222222");
    static final UUID TEXT_DEFINITION = UUID.fromString("33333333-3333-4333-8333-333333333333");

    private SubmissionFixtures() {
    }

    static TemplateLine wdn() {
        return new TemplateLine(UUID.fromString("44444444-4444-4444-8444-444444444441"), List.of(), WDN_DEFINITION, "WDN",
                "Withdrawn", ResultLevel.OFFENCE, "F", null, null, List.of());
    }

    static TemplateLine text(final String value) {
        return new TemplateLine(UUID.fromString("44444444-4444-4444-8444-444444444442"), List.of(), TEXT_DEFINITION, "TEXT",
                "Text", ResultLevel.CASE, "A", Boolean.FALSE, null,
                List.of(new TemplatePrompt(UUID.fromString("55555555-5555-4555-8555-555555555555"), "text",
                        "Text", value, null)));
    }

    /**
     * A submission of one withdrawn line.
     *
     * @param bulkId     the batch
     * @param hearingIds the hearings
     * @return the submission
     */
    public static Submission submission(final UUID bulkId, final List<UUID> hearingIds) {
        return new Submission(bulkId, COURT, DAY, hearingIds, List.of(wdn()), AttendanceType.NOT_PRESENT);
    }
}

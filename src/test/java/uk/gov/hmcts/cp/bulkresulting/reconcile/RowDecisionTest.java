package uk.gov.hmcts.cp.bulkresulting.reconcile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;

/**
 * The values a settling decision may carry (006 data-model.md, Statuses and codes written): a settle as
 * shared is SUCCESS or SHARED_ELSEWHERE only, NOT_ELIGIBLE carries NOT_PERMITTED only, a resume sets
 * ATTENDANCE_SENT or DRAFT_SAVED only, and a give-up and a check's result carry only the combinations the
 * decider makes. Every fixture is synthetic.
 */
@DisplayName("Settling decisions' values")
class RowDecisionTest {

    private static final UUID SHARER = UUID.fromString("77777777-7777-4777-8777-777777777d01");
    private static final Instant DAY_START = Instant.parse("2026-12-01T00:00:00Z");

    @Nested
    @DisplayName("Settle (FR-013 (a), (b))")
    class Settle {

        @Test
        @DisplayName("SUCCESS and SHARED_ELSEWHERE are accepted")
        void construct_with_a_shared_status_should_be_accepted() {
            assertThat(new RowDecision.Settle(ReconcileStatus.SUCCESS, SHARER, DAY_START).status())
                    .isEqualTo(ReconcileStatus.SUCCESS);
            assertThat(new RowDecision.Settle(ReconcileStatus.SHARED_ELSEWHERE, null, null).status())
                    .isEqualTo(ReconcileStatus.SHARED_ELSEWHERE);
        }

        @Test
        @DisplayName("NOT_SHARED is refused: it is written only by a give-up")
        void construct_with_not_shared_should_be_refused() {
            assertThatThrownBy(() -> new RowDecision.Settle(ReconcileStatus.NOT_SHARED, SHARER, DAY_START))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A settle as shared writes SUCCESS or SHARED_ELSEWHERE, not NOT_SHARED");
        }

        @Test
        @DisplayName("No status is refused")
        void construct_with_no_status_should_be_refused() {
            assertThatThrownBy(() -> new RowDecision.Settle(null, SHARER, DAY_START))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A settle as shared writes SUCCESS or SHARED_ELSEWHERE, not null");
        }
    }

    @Nested
    @DisplayName("NotEligible (FR-012)")
    class NotEligible {

        @Test
        @DisplayName("NOT_PERMITTED is accepted")
        void construct_with_not_permitted_should_be_accepted() {
            assertThat(new RowDecision.NotEligible(ReconcileFailureCode.NOT_PERMITTED).failureCode())
                    .isEqualTo(ReconcileFailureCode.NOT_PERMITTED);
        }

        @Test
        @DisplayName("Any other failure code, or none, is refused")
        void construct_with_any_other_code_should_be_refused() {
            assertThatThrownBy(() -> new RowDecision.NotEligible(ReconcileFailureCode.OUTCOME_NOT_CONFIRMED))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("NOT_ELIGIBLE carries NOT_PERMITTED, not OUTCOME_NOT_CONFIRMED");
            assertThatThrownBy(() -> new RowDecision.NotEligible(ReconcileFailureCode.UNATTRIBUTED))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("NOT_ELIGIBLE carries NOT_PERMITTED, not UNATTRIBUTED");
            assertThatThrownBy(() -> new RowDecision.NotEligible(null))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("NOT_ELIGIBLE carries NOT_PERMITTED, not null");
        }
    }

    @Nested
    @DisplayName("Resume (FR-017)")
    class Resume {

        @Test
        @DisplayName("ATTENDANCE_SENT and DRAFT_SAVED are accepted")
        void construct_with_a_resume_step_should_be_accepted() {
            assertThat(new RowDecision.Resume(Step.ATTENDANCE_SENT).step()).isEqualTo(Step.ATTENDANCE_SENT);
            assertThat(new RowDecision.Resume(Step.DRAFT_SAVED).step()).isEqualTo(Step.DRAFT_SAVED);
        }

        @Test
        @DisplayName("Any other step, or none, is refused: a save resend goes to READ by its own decision")
        void construct_with_any_other_step_should_be_refused() {
            assertThatThrownBy(() -> new RowDecision.Resume(Step.READ))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A resume sets ATTENDANCE_SENT or DRAFT_SAVED, not READ");
            assertThatThrownBy(() -> new RowDecision.Resume(Step.SHARE_SENT))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A resume sets ATTENDANCE_SENT or DRAFT_SAVED, not SHARE_SENT");
            assertThatThrownBy(() -> new RowDecision.Resume(Step.DRAFT_SENT))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A resume sets ATTENDANCE_SENT or DRAFT_SAVED, not DRAFT_SENT");
            assertThatThrownBy(() -> new RowDecision.Resume(null))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A resume sets ATTENDANCE_SENT or DRAFT_SAVED, not null");
        }
    }

    @Nested
    @DisplayName("GiveUp (FR-019)")
    class GiveUp {

        private static final String REFUSED = "A give-up writes NOT_SHARED (OUTCOME_NOT_CONFIRMED, VERIFIED or "
                + "UNVERIFIED) or SHARED_ELSEWHERE (UNATTRIBUTED, no check), not ";

        private void assertRefused(final ReconcileStatus status, final ReconcileFailureCode code, final GiveUpCheck check) {
            assertThatThrownBy(() -> new RowDecision.GiveUp(status, code, check))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage(REFUSED + status + " (" + code + ", " + check + ")");
        }

        @Test
        @DisplayName("Every give-up the decider makes is accepted")
        void construct_with_a_combination_the_decider_makes_should_be_accepted() {
            assertThat(new RowDecision.GiveUp(ReconcileStatus.NOT_SHARED, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED,
                    GiveUpCheck.VERIFIED).check()).isEqualTo(GiveUpCheck.VERIFIED);
            assertThat(new RowDecision.GiveUp(ReconcileStatus.NOT_SHARED, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED,
                    GiveUpCheck.UNVERIFIED).check()).isEqualTo(GiveUpCheck.UNVERIFIED);
            assertThat(new RowDecision.GiveUp(ReconcileStatus.SHARED_ELSEWHERE, ReconcileFailureCode.UNATTRIBUTED,
                    null).check()).isNull();
        }

        @Test
        @DisplayName("Every other status, code and check together is refused")
        void construct_with_any_other_combination_should_be_refused() {
            assertRefused(ReconcileStatus.NOT_SHARED, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, null);
            assertRefused(ReconcileStatus.NOT_SHARED, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.CORRECTED);
            assertRefused(ReconcileStatus.NOT_SHARED, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, GiveUpCheck.EXPIRED);
            assertRefused(ReconcileStatus.NOT_SHARED, ReconcileFailureCode.UNATTRIBUTED, GiveUpCheck.VERIFIED);
            assertRefused(ReconcileStatus.NOT_SHARED, null, GiveUpCheck.VERIFIED);
            assertRefused(ReconcileStatus.SHARED_ELSEWHERE, ReconcileFailureCode.UNATTRIBUTED, GiveUpCheck.UNVERIFIED);
            assertRefused(ReconcileStatus.SHARED_ELSEWHERE, ReconcileFailureCode.OUTCOME_NOT_CONFIRMED, null);
            assertRefused(ReconcileStatus.SUCCESS, ReconcileFailureCode.UNATTRIBUTED, null);
            assertRefused(null, null, null);
        }
    }

    @Nested
    @DisplayName("CheckOutcome (FR-021a)")
    class CheckOutcome {

        private static final String REFUSED = "A check writes CORRECTED with a sharer and shared time, or VERIFIED or no "
                + "state with neither, not ";

        private void assertRefused(final GiveUpCheck check, final UUID sharedBy, final Instant sharedAt,
                                   final String given) {
            assertThatThrownBy(() -> new RowDecision.CheckOutcome(check, sharedBy, sharedAt))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage(REFUSED + given);
        }

        @Test
        @DisplayName("Every check result the decider makes is accepted")
        void construct_with_a_combination_the_decider_makes_should_be_accepted() {
            assertThat(new RowDecision.CheckOutcome(GiveUpCheck.CORRECTED, SHARER, DAY_START).sharedBy())
                    .isEqualTo(SHARER);
            assertThat(new RowDecision.CheckOutcome(GiveUpCheck.VERIFIED, null, null).check())
                    .isEqualTo(GiveUpCheck.VERIFIED);
            assertThat(new RowDecision.CheckOutcome(null, null, null).check()).isNull();
        }

        @Test
        @DisplayName("Any other state, a correction with no sharer or time, or a sharer or time on any other is refused")
        void construct_with_any_other_combination_should_be_refused() {
            assertRefused(GiveUpCheck.UNVERIFIED, null, null, "UNVERIFIED with sharer absent and shared time absent");
            assertRefused(GiveUpCheck.EXPIRED, null, null, "EXPIRED with sharer absent and shared time absent");
            assertRefused(GiveUpCheck.CORRECTED, null, null, "CORRECTED with sharer absent and shared time absent");
            assertRefused(GiveUpCheck.CORRECTED, SHARER, null, "CORRECTED with sharer given and shared time absent");
            assertRefused(GiveUpCheck.CORRECTED, null, DAY_START, "CORRECTED with sharer absent and shared time given");
            assertRefused(GiveUpCheck.VERIFIED, SHARER, DAY_START, "VERIFIED with sharer given and shared time given");
            assertRefused(null, SHARER, null, "null with sharer given and shared time absent");
        }
    }
}

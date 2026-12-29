package uk.gov.hmcts.cp.bulkresulting.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitDecision;

/**
 * 006's expired-wait rule (US1 scenarios 1 to 3; FR-002): an attendance is repeated once with its
 * id, then moved to UNCONFIRMED; a save or a share is moved to UNCONFIRMED at once; the rule never
 * answers WAIT. Every id is synthetic.
 */
@DisplayName("Reconcile's expired-wait rule")
class ReconcileExpiredWaitRuleTest {

    private static final String CURRENT = "b0000000-0000-4000-8000-000000000001:h1:2026-12-01:1:att:d1";
    private static final String OTHER = "b0000000-0000-4000-8000-000000000001:h1:2026-12-01:1:att:d0";

    private final ReconcileExpiredWaitRule rule = new ReconcileExpiredWaitRule();

    @Nested
    @DisplayName("An attendance")
    class Attendance {

        @Test
        void decide_attendanceWithNoRepeatMarker_should_repeat() {
            assertThat(rule.decide(Step.ATTENDANCE_SENT, CURRENT, null))
                    .as("expected REPEAT").isEqualTo(ExpiredWaitDecision.REPEAT);
        }

        @Test
        void decide_attendanceWhoseMarkerNamesAnotherId_should_repeat() {
            assertThat(rule.decide(Step.ATTENDANCE_SENT, CURRENT, OTHER))
                    .as("expected REPEAT").isEqualTo(ExpiredWaitDecision.REPEAT);
        }

        @Test
        void decide_attendanceAlreadyRepeatedWithItsId_should_unconfirm() {
            assertThat(rule.decide(Step.ATTENDANCE_SENT, CURRENT, String.valueOf(CURRENT.toCharArray())))
                    .as("expected UNCONFIRM: the marker equals the current id").isEqualTo(ExpiredWaitDecision.UNCONFIRM);
        }
    }

    static Stream<Arguments> savesAndShares() {
        return Stream.of(Step.DRAFT_SENT, Step.SHARE_SENT)
                .flatMap(step -> Stream.of(Arguments.of(step, null), Arguments.of(step, CURRENT),
                        Arguments.of(step, OTHER)));
    }

    @ParameterizedTest(name = "{0} with marker {1}")
    @MethodSource("savesAndShares")
    @DisplayName("A save or a share, with any marker, is moved to UNCONFIRMED")
    void decide_saveOrShare_should_unconfirm(final Step step, final String marker) {
        assertThat(rule.decide(step, CURRENT, marker)).as("expected UNCONFIRM").isEqualTo(ExpiredWaitDecision.UNCONFIRM);
    }

    @ParameterizedTest
    @EnumSource(Step.class)
    @DisplayName("Never WAIT, for any step and marker")
    void decide_anyStep_should_never_wait(final Step step) {
        assertThat(Stream.of(null, CURRENT, OTHER).map(marker -> rule.decide(step, CURRENT, marker)))
                .as("never WAIT for " + step).doesNotContain(ExpiredWaitDecision.WAIT);
    }
}

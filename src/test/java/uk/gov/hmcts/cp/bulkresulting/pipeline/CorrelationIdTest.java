package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.BULK;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.D1;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.DAY;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.HEARING;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId.CommandStep;

class CorrelationIdTest {

    private static final String ATTENDANCE = BULK + ":" + HEARING + ":2026-12-01:1:att:" + D1;

    @Test
    void attendance_id_should_name_batch_hearing_day_attempt_step_and_defendant() {
        assertThat(CorrelationId.attendance(new HearingRowRef(BULK, HEARING), DAY, 1, D1).value()).isEqualTo(ATTENDANCE);
    }

    @Test
    void parse_of_an_issued_id_should_give_its_parts_back() {
        final CorrelationId id = CorrelationId.parse(ATTENDANCE).orElseThrow();

        assertThat(id.step()).isEqualTo(CommandStep.ATTENDANCE);
        assertThat(id.defendantId()).isEqualTo(D1);
        assertThat(id.attempt()).isOne();
        assertThat(id.toString()).isEqualTo(ATTENDANCE);
        assertThat(CorrelationId.parse(BULK + ":" + HEARING + ":2026-12-01:2:save").orElseThrow().step())
                .isEqualTo(CommandStep.SAVE);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"ui-session-1", "a:b:c:d:e", "%s:%s:2026-12-01:1:att", "%s:%s:2026-12-01:1:save:%s",
        "%s:%s:2026-13-01:1:save", "%s:%s:2026-12-01:0:save", "%s:%s:2026-12-01:x:save", "%s:%s:2026-12-01:1:read",
        "%s:%s:2026-12-01:01:save", "%S:%s:2026-12-01:1:save", "%s:%s:2026-12-01:1:share:extra:part"})
    void anything_else_should_be_foreign(final String template) {
        final String value = template == null ? null : template.formatted(BULK, HEARING, D1);

        assertThat(CorrelationId.parse(value)).isEmpty();
    }

    @Test
    void a_defendant_on_save_or_none_on_attendance_should_be_refused() {
        assertThatThrownBy(() -> new CorrelationId(BULK, HEARING, DAY, 1, CommandStep.SAVE, D1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CorrelationId(BULK, HEARING, DAY, 1, CommandStep.ATTENDANCE, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

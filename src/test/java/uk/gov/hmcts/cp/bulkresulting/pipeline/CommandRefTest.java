package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** A command's reference (004 FR-043): never the correlation id as sent. Every fixture is synthetic. */
@DisplayName("The command reference (004 FR-043)")
class CommandRefTest {

    private static final UUID BULK = UUID.fromString("b1000000-0000-4000-8000-000000000a01");
    private static final UUID BATCH_REF = UUID.fromString("c1000000-0000-4000-8000-000000000a01");
    private static final UUID HEARING = UUID.fromString("a1000000-0000-4000-8000-000000000a01");
    private static final UUID FIRST = UUID.fromString("d1000000-0000-4000-8000-000000000a01");
    private static final UUID SECOND = UUID.fromString("d1000000-0000-4000-8000-000000000a02");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final HearingRowRef ROW = new HearingRowRef(BULK, HEARING);
    private static final String TAIL = ":" + HEARING + ":2026-12-01:2:";
    /** The first defendant is read in both cases, the second in the second case only. */
    private static final ReadTargets TARGETS = new ReadTargets(List.of(caseOf(FIRST), caseOf(FIRST, SECOND)));

    private static ReadTargets.CaseTargets caseOf(final UUID... defendants) {
        return new ReadTargets.CaseTargets(UUID.fromString("ca000000-0000-4000-8000-000000000a01"), List.of(defendants)
                .stream().map(defendant -> new ReadTargets.DefendantTargets(defendant, null, List.of())).toList());
    }

    @Test
    @DisplayName("An attendance's defendant is named by its position, from 1, among the distinct defendants read")
    void from_an_attendance_should_name_the_defendant_by_its_position() {
        assertThat(CommandRef.from(CorrelationId.attendance(ROW, DAY, 2, FIRST), null, TARGETS))
                .contains(BULK + TAIL + "att:1");
        assertThat(CommandRef.from(CorrelationId.attendance(ROW, DAY, 2, SECOND), BATCH_REF, TARGETS))
                .contains(BATCH_REF + TAIL + "att:2");
    }

    @Test
    @DisplayName("An attendance whose defendant's position is unknown has no reference, withheld or not")
    void from_an_attendance_with_no_position_should_be_empty() {
        assertThat(CommandRef.from(CorrelationId.attendance(ROW, DAY, 2, FIRST), BATCH_REF, null)).isEmpty();
        assertThat(CommandRef.from(CorrelationId.attendance(ROW, DAY, 2, SECOND), null,
                new ReadTargets(List.of(caseOf(FIRST))))).isEmpty();
    }

    @Test
    @DisplayName("A save or share has a reference only where the bulkId is withheld: otherwise it would be the id sent")
    void from_a_save_or_share_should_name_a_withheld_batch_only() {
        assertThat(CommandRef.from(CorrelationId.save(ROW, DAY, 2), BATCH_REF, TARGETS)).contains(BATCH_REF + TAIL + "save");
        assertThat(CommandRef.from(CorrelationId.share(ROW, DAY, 2), BATCH_REF, null)).contains(BATCH_REF + TAIL + "share");
        assertThat(CommandRef.from(CorrelationId.save(ROW, DAY, 2), null, TARGETS)).isEmpty();
        assertThat(CommandRef.from(CorrelationId.share(ROW, DAY, 2), null, TARGETS)).isEmpty();
    }

    @Test
    @DisplayName("A batchRef equal to the bulkId withholds nothing: a save or share has no reference, never the id sent")
    void from_with_the_bulk_id_as_batch_ref_should_be_as_for_a_batch_shown() {
        assertThat(CommandRef.from(CorrelationId.save(ROW, DAY, 2), BULK, TARGETS)).isEmpty();
        assertThat(CommandRef.from(CorrelationId.share(ROW, DAY, 2), BULK, TARGETS)).isEmpty();
        assertThat(CommandRef.from(CorrelationId.attendance(ROW, DAY, 2, FIRST), BULK, TARGETS))
                .contains(BULK + TAIL + "att:1");
    }
}

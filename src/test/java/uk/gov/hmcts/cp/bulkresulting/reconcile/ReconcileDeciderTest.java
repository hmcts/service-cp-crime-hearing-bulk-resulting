package uk.gov.hmcts.cp.bulkresulting.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLine;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;

/**
 * Reconcile's decisions for one row from its reads (006 data-model.md, Settling; FR-012, FR-013), as
 * plain unit tests. Every fixture is synthetic.
 */
@DisplayName("Reconcile's decisions")
class ReconcileDeciderTest {

    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000b01");
    private static final UUID HEARING = UUID.fromString("a0000000-0000-4000-8000-000000000b01");
    private static final UUID OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000b01");
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777b01");
    private static final Instant THEN = Instant.parse("2026-12-23T10:00:00Z");

    @Test
    @DisplayName("A row whose batch template gives no line count is left unchanged, however its day reads")
    void a_row_with_no_template_line_count_should_be_left_unchanged() {
        final UnconfirmedRow row = new UnconfirmedRow(BULK, null, HEARING, 3, "UNCONFIRMED", Step.SHARE_SENT, 1, 2,
                Set.of(OFFENCE), List.of(), true, null, Park.NONE, null, null, THEN, THEN, SUBMITTER,
                LocalDate.parse("2026-12-01"), null, false, true, true, true);
        final ReadOutcome shared = new ReadOutcome.ShareLines(List.of(new ShareLine(
                UUID.fromString("10000000-0000-4000-8000-000000000b01"), OFFENCE, LocalDate.parse("2026-12-01"),
                SUBMITTER)));

        assertThat(new ReconcileDecider().decide(row, shared)).isEqualTo(new RowDecision.Unchanged());
    }
}

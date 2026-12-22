package uk.gov.hmcts.cp.bulkresulting.submit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Telemetry reference (FR-033a)")
class TelemetryReferenceTest {

    private static final UUID SUBMITTER = UUID.randomUUID();
    private static final UUID DEFENDANT = UUID.randomUUID();
    private static final List<HearingFacts> HEARINGS = List.of(
            new HearingFacts(UUID.randomUUID(), UUID.randomUUID(), List.of(LocalDate.of(2026, 12, 1)),
                    List.of(UUID.randomUUID()), Set.of(DEFENDANT)));

    @Test
    void decide_with_an_unrelated_bulk_id_should_withhold_nothing() {
        assertThat(TelemetryReference.decide(UUID.randomUUID(), SUBMITTER, HEARINGS)).isNull();
    }

    @Test
    void decide_with_the_submitters_id_as_bulk_id_should_give_a_new_reference() {
        final UUID reference = TelemetryReference.decide(SUBMITTER, SUBMITTER, HEARINGS);

        assertThat(reference).isNotNull().isNotEqualTo(SUBMITTER);
    }

    @Test
    void decide_with_a_defendant_id_as_bulk_id_should_give_a_different_reference_each_time() {
        final UUID first = TelemetryReference.decide(DEFENDANT, SUBMITTER, HEARINGS);
        final UUID second = TelemetryReference.decide(DEFENDANT, SUBMITTER, HEARINGS);

        assertThat(first).isNotNull().isNotEqualTo(DEFENDANT).isNotEqualTo(second);
    }
}

package uk.gov.hmcts.cp.bulkresulting.submit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.hmcts.cp.bulkresulting.search.InvalidFilterException;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BatchRecords;

@DisplayName("The support reads (003 FR-026 to FR-028)")
class BatchReadsTest {

    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000001");
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID USER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final Instant CREATED = Instant.parse("2026-12-01T09:00:00Z");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);

    private final BatchRecords records = mock(BatchRecords.class);
    private final BatchReads reads = new BatchReads(records);

    @Nested
    @DisplayName("GET /batches/{bulkId}")
    class Detail {

        @Test
        void batch_should_be_the_batch_as_recorded() {
            final BatchView batch = new BatchView(BULK, BULK.toString(), CREATED, USER, COURT, DAY, "IN_PROGRESS",
                    "IN_PERSON", "enforce", List.of("WDN"), 1, 0, List.of());
            when(records.batch(BULK)).thenReturn(Optional.of(batch));

            assertThat(reads.batch(BULK)).isEqualTo(batch);
        }

        @Test
        void batch_of_an_unknown_bulk_id_should_be_not_found() {
            when(records.batch(BULK)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> reads.batch(BULK)).isInstanceOf(BatchNotFoundException.class)
                    .hasMessageNotContaining(BULK.toString());
        }
    }

    @Nested
    @DisplayName("GET /batches?court&days")
    class Listing {

        @Test
        void at_court_without_days_should_look_back_30_days() {
            final List<BatchSummaryView> batches = List.of(new BatchSummaryView(BULK, BULK.toString(), CREATED, USER,
                    DAY, "REFUSED", 0, 2));
            when(records.atCourt(COURT, 30)).thenReturn(batches);

            assertThat(reads.atCourt(COURT, null)).isEqualTo(batches);
            verify(records).atCourt(COURT, 30);
        }

        @ParameterizedTest
        @ValueSource(ints = {1, 7, 90})
        void at_court_should_look_back_the_days_given_from_1_to_90(final int days) {
            when(records.atCourt(COURT, days)).thenReturn(List.of());

            assertThat(reads.atCourt(COURT, days)).isEmpty();
            verify(records).atCourt(COURT, days);
        }

        @ParameterizedTest
        @ValueSource(ints = {-1, 0, 91, Integer.MAX_VALUE})
        void at_court_with_days_outside_1_to_90_should_be_an_invalid_filter_with_no_read(final int days) {
            assertThatThrownBy(() -> reads.atCourt(COURT, days)).isInstanceOf(InvalidFilterException.class);
            verifyNoInteractions(records);
        }

        @Test
        void at_court_without_a_court_should_be_an_invalid_filter_with_no_read() {
            assertThatThrownBy(() -> reads.atCourt(null, 7)).isInstanceOf(InvalidFilterException.class);
            verifyNoInteractions(records);
        }
    }
}

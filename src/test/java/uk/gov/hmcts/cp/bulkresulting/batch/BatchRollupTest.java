package uk.gov.hmcts.cp.bulkresulting.batch;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class BatchRollupTest {

    private static final UUID BULK = UUID.randomUUID();
    private static final UUID HEARING = UUID.randomUUID();

    private static JdbcClient releasing(final int released) {
        final JdbcClient jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
        when(jdbc.sql(contains("UPDATE bulk_inflight")).param(anyString(), any()).param(anyString(), any()).update())
                .thenReturn(released);
        when(jdbc.sql(contains("UPDATE bulk_resulting b")).param(anyString(), any()).update()).thenReturn(1);
        return jdbc;
    }

    @Test
    void a_release_that_matches_the_held_slot_should_pass() {
        assertThatCode(() -> BatchRollup.freeSlotAndRollUp(releasing(1), BULK, HEARING, true, BatchRollup.UNBOUNDED))
                .doesNotThrowAnyException();
        assertThatCode(() -> BatchRollup.freeSlotAndRollUp(releasing(0), BULK, HEARING, false, BatchRollup.UNBOUNDED))
                .doesNotThrowAnyException();
    }

    @Test
    void a_release_that_changed_other_than_the_held_slot_should_throw_to_roll_back() {
        assertThatThrownBy(() -> BatchRollup.freeSlotAndRollUp(releasing(0), BULK, HEARING, true, BatchRollup.UNBOUNDED))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> BatchRollup.freeSlotAndRollUp(releasing(1), BULK, HEARING, false, BatchRollup.UNBOUNDED))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void a_write_that_changed_other_than_one_row_should_throw() {
        assertThatThrownBy(() -> BatchRollup.exactlyOne(0, "slot take")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("slot take");
        assertThatThrownBy(() -> BatchRollup.exactlyOne(2, "slot take")).isInstanceOf(IllegalStateException.class);
        assertThatCode(() -> BatchRollup.exactlyOne(1, "slot take")).doesNotThrowAnyException();
    }
}

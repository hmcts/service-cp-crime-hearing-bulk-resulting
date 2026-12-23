package uk.gov.hmcts.cp.bulkresulting.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;

/**
 * How a reconcile candidate names its batch to the hooks and log lines (006 T014, T016): the bulkId,
 * with the {@code batchRef} as the log reference where 003 FR-033a withholds the bulkId. Every fixture is
 * synthetic.
 */
@DisplayName("A candidate's batch reference")
class CandidateBulkRefTest {

    private static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000951");
    private static final UUID BATCH_REF = UUID.fromString("c0000000-0000-4000-8000-000000000951");
    private static final UUID HEARING = UUID.fromString("a0000000-0000-4000-8000-000000000951");
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777951");
    private static final Instant AT = Instant.parse("2026-12-23T10:00:00Z");
    private static final LocalDate DAY = LocalDate.parse("2026-12-01");

    private static UnconfirmedRow unconfirmed(final UUID batchRef) {
        return new UnconfirmedRow(BULK, batchRef, HEARING, 1, "UNCONFIRMED", Step.SHARE_SENT, 1, 2, Set.of(),
                List.of(), false, null, Park.NONE, null, null, AT, AT, SUBMITTER, DAY, 1, false, false, false, false);
    }

    private static GiveUpCheckRow check(final UUID batchRef) {
        return new GiveUpCheckRow(BULK, batchRef, HEARING, 1, Step.SHARE_SENT, 1, Set.of(), null, null, AT, AT,
                SUBMITTER, DAY, 1, false);
    }

    @Test
    void an_unconfirmed_row_with_no_batch_ref_should_be_logged_by_its_bulk_id() {
        assertThat(unconfirmed(null).bulkRef()).isEqualTo(new BulkRef(BULK, BULK));
    }

    @Test
    void an_unconfirmed_row_with_a_batch_ref_should_be_logged_by_it() {
        assertThat(unconfirmed(BATCH_REF).bulkRef()).isEqualTo(new BulkRef(BULK, BATCH_REF));
    }

    @Test
    void a_give_up_check_with_no_batch_ref_should_be_logged_by_its_bulk_id() {
        assertThat(check(null).bulkRef()).isEqualTo(new BulkRef(BULK, BULK));
    }

    @Test
    void a_give_up_check_with_a_batch_ref_should_be_logged_by_it() {
        assertThat(check(BATCH_REF).bulkRef()).isEqualTo(new BulkRef(BULK, BATCH_REF));
    }
}

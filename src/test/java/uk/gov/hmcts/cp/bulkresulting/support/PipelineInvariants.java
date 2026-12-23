package uk.gov.hmcts.cp.bulkresulting.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The invariants every multi-instance suite checks (004 plan.md, Test plan; data-model.md, Slot
 * integrity): both sides of every slot agree, no more slots are held than the largest cap any instance
 * ran with and none above it, only an open row holds a slot, and a row under a live claim holds one.
 */
public final class PipelineInvariants {

    private PipelineInvariants() {
    }

    /**
     * Checks the invariants at a sampled moment, runs possibly in progress.
     *
     * @param jdbc       the JDBC client
     * @param largestCap the largest cap any instance has run with
     */
    public static void check(final JdbcClient jdbc, final int largestCap) {
        assertThat(count(jdbc, """
                SELECT count(*) FROM bulk_inflight s
                FULL JOIN bulk_resulting_hearing h ON h.inflight_slot = s.token_id
                WHERE (s.hearing_id IS NOT NULL OR h.inflight_slot IS NOT NULL)
                  AND (s.hearing_id IS DISTINCT FROM h.hearing_id OR s.bulk_id IS DISTINCT FROM h.bulk_id)"""))
                .as("both sides of every slot agree").isZero();
        assertThat(held(jdbc)).as("never more slots held than the largest cap").isLessThanOrEqualTo(largestCap);
        assertThat(count(jdbc, "SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL AND token_id > "
                + largestCap)).as("no slot above the largest cap held").isZero();
        assertThat(count(jdbc, """
                SELECT count(*) FROM bulk_resulting_hearing
                WHERE inflight_slot IS NOT NULL AND status NOT IN ('PENDING', 'IN_PROGRESS')"""))
                .as("only an open row holds a slot").isZero();
        assertThat(count(jdbc, """
                SELECT count(*) FROM bulk_resulting_hearing
                WHERE claim_token IS NOT NULL AND claim_expires_at > now() AND inflight_slot IS NULL"""))
                .as("a row under a live claim holds a slot").isZero();
    }

    /**
     * Checks the invariants once every run has ended: also, no row is left claimed.
     *
     * @param jdbc       the JDBC client
     * @param largestCap the largest cap any instance has run with
     */
    public static void checkAtRest(final JdbcClient jdbc, final int largestCap) {
        check(jdbc, largestCap);
        assertThat(count(jdbc, "SELECT count(*) FROM bulk_resulting_hearing WHERE claim_token IS NOT NULL"))
                .as("no row left claimed once every run has ended").isZero();
    }

    /**
     * The slots held.
     *
     * @param jdbc the JDBC client
     * @return how many
     */
    public static int held(final JdbcClient jdbc) {
        return count(jdbc, "SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL");
    }

    private static int count(final JdbcClient jdbc, final String sql) {
        return jdbc.sql(sql).query(Integer.class).single();
    }
}

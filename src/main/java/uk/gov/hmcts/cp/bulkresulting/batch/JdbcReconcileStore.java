package uk.gov.hmcts.cp.bulkresulting.batch;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import uk.gov.hmcts.cp.bulkresulting.reconcile.GiveUpCheckRow;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileStore;
import uk.gov.hmcts.cp.bulkresulting.reconcile.TakenSlot;
import uk.gov.hmcts.cp.bulkresulting.reconcile.UnconfirmedRow;

/**
 * Reconcile's store over the batch tables (006 plan.md, One run; data-model.md, Timing).
 */
public class JdbcReconcileStore implements ReconcileStore {

    private final JdbcClient jdbcClient;
    private final Duration giveUpBudget;
    private final Duration eventWait;
    private final Duration verificationPeriod;

    /**
     * Creates the store.
     *
     * @param jdbcClient         the JDBC client
     * @param giveUpBudget       reconcile's give-up budget
     * @param eventWait          004's event wait: the settle delay
     * @param verificationPeriod how long an unverified give-up is checked
     */
    public JdbcReconcileStore(final JdbcClient jdbcClient, final Duration giveUpBudget, final Duration eventWait,
                              final Duration verificationPeriod) {
        this.jdbcClient = jdbcClient;
        this.giveUpBudget = giveUpBudget;
        this.eventWait = eventWait;
        this.verificationPeriod = verificationPeriod;
    }

    @Override
    public List<UnconfirmedRow> unconfirmed(final Instant runStart) {
        return List.of();
    }

    @Override
    public List<GiveUpCheckRow> giveUpChecks(final Instant runStart, final int limit) {
        return List.of();
    }

    @Override
    public int unverifiedCount() {
        return 0;
    }

    @Override
    public List<TakenSlot> takenSlots() {
        return List.of();
    }
}

package uk.gov.hmcts.cp.bulkresulting.reconcile;

/**
 * Decides what one row's reads mean (006 data-model.md, Settling; FR-012, FR-013). Pure: it writes
 * nothing and reads nothing but its arguments.
 */
public class ReconcileDecider {

    /**
     * The decision for one UNCONFIRMED row from its share read.
     *
     * @param row   the row
     * @param share the share read
     * @return the decision
     */
    public RowDecision decide(final UnconfirmedRow row, final ReadOutcome share) {
        return new RowDecision.Unchanged();
    }
}

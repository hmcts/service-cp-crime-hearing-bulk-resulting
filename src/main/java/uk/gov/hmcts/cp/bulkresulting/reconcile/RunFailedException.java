package uk.gov.hmcts.cp.bulkresulting.reconcile;

/**
 * A change of the run failed on a database failure other than the fence's own: the run stops as
 * {@link RunOutcome#FAILED} and the rest is carried forward (006 plan.md, Run, lock and fence).
 */
public class RunFailedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param sqlState the failure's SQLSTATE, or null
     */
    public RunFailedException(final String sqlState) {
        super("Reconcile change failed: sqlState=" + sqlState);
    }
}

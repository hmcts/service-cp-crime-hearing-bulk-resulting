package uk.gov.hmcts.cp.bulkresulting.reconcile;

/**
 * A change of the run was cut off by its fence (the lease lost, the cutoff reached), the cutoff passed
 * while the run waited on a read, or the run was stopped or interrupted as the service closed: the run stops as {@link RunOutcome#CUT_OFF} and the rest is carried
 * forward (006 plan.md, Run, lock and fence).
 */
public class RunCutOffException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param reason the bounded reason
     */
    public RunCutOffException(final String reason) {
        super("Reconcile change cut off: " + reason);
    }

    /**
     * Creates the exception with its cause.
     *
     * @param reason the bounded reason
     * @param cause  what showed the cut-off
     */
    public RunCutOffException(final String reason, final Throwable cause) {
        super("Reconcile change cut off: " + reason, cause);
    }
}
